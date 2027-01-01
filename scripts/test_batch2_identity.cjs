// 14 的私有浏览器执行器。口令仅走父进程匿名管道，令牌只在进程内使用。
const { chromium } = require('../console/node_modules/playwright');
const { createHash, randomBytes } = require('node:crypto');
const assert = require('node:assert/strict');
const sessions = new Map();
let browser, stage;

async function login({ issuer, site, org, client, role, password, subject, group }) {
  const context = await browser.newContext();
  await context.route('**/*', (route) =>
    [issuer, site].includes(new URL(route.request().url()).origin) ? route.continue() : route.abort(),
  );
  const page = await context.newPage();
  stage = 'discovery';
  await page.goto(site + '/login');
  await page.locator('#oidc-tenant').fill(org);
  await page.getByRole('button', { name: '使用统一身份登录' }).click();
  await page.waitForURL((url) => url.origin === issuer, { waitUntil: 'commit' });
  const params = new URL(page.url()).searchParams;
  assert.equal(params.get('code_challenge_method'), 'S256');
  assert.equal(params.get('redirect_uri'), site + '/callback');
  stage = 'credentials';
  await page.locator('input#username').fill(role);
  assert.equal(new URL(page.url()).origin, issuer);
  await page.locator('input#password').fill(password);
  const response = page.waitForResponse(
    (r) => r.url().startsWith(issuer + '/api/login/oauth/access_token') && r.request().method() === 'POST',
  );
  stage = 'exchange';
  await page.locator('button[type=submit]').click();
  const exchange = await response;
  assert(exchange.ok());
  const form = new URLSearchParams(exchange.request().postData());
  assert(!form.has('client_secret') && form.has('code_verifier'));
  assert.equal(form.get('client_id'), client);
  assert.equal(
    createHash('sha256').update(form.get('code_verifier')).digest('base64url'),
    params.get('code_challenge'),
  );
  const { access_token: access, refresh_token: refresh } = await exchange.json();
  const claims = JSON.parse(Buffer.from(access.split('.')[1], 'base64url'));
  stage = 'claims';
  assert.equal(claims.sub, subject);
  assert.equal(claims.owner, org);
  assert.equal(claims.iss, issuer);
  assert.equal(claims.tokenType, 'access-token');
  assert.deepEqual([claims.aud].flat(), [client]);
  assert.equal(claims.azp + '-org-' + org, client);
  stage = 'group';
  if (group) assert(claims.groups.includes(org + '/' + group));
  // 仅经办人保持旧页面、第二标签与刷新上下文，其余主体用同源探针并回收登录页。
  const second = role === 'maker' ? await context.newPage() : null;
  if (second) await second.goto(site + '/login');
  sessions.set(org + '/' + role, { page, second, access, refresh, site, issuer, client, subject });
  if (role !== 'maker' && role !== 'bound') {
    sessions.get(org + '/' + role).page = sessions.get(org + '/bound').page;
    await context.close();
  }
  return { org, role, group, sid: !!claims.sid, challenge: params.get('code_challenge') };
}

// 用第二个合法应用独立换取同一主体的错误受众，保持签发方和组织不变。
async function audience({ org, password, client }) {
  const subject = sessions.get(org + '/bound');
  const { issuer, site } = subject;
  const context = await browser.newContext();
  await context.route('**/*', (route) =>
    [issuer, site].includes(new URL(route.request().url()).origin) ? route.continue() : route.abort(),
  );
  const meta = await context.request.get(issuer + '/.well-known/openid-configuration', { maxRedirects: 0 });
  const { authorization_endpoint, token_endpoint } = await meta.json();
  assert.equal(new URL(authorization_endpoint).origin, issuer);
  assert.equal(new URL(token_endpoint).origin, issuer);
  const verifier = randomBytes(32).toString('base64url');
  const challenge = createHash('sha256').update(verifier).digest('base64url');
  const state = randomBytes(24).toString('hex');
  const fields = { client_id: client, redirect_uri: site + '/callback' };
  const page = await context.newPage();
  await page.goto(
    authorization_endpoint +
      '?' +
      new URLSearchParams({
        ...fields,
        state,
        response_type: 'code',
        scope: 'openid profile',
        code_challenge: challenge,
        code_challenge_method: 'S256',
      }),
  );
  await page.locator('input#username').fill('bound');
  assert.equal(new URL(page.url()).origin, issuer);
  await page.locator('input#password').fill(password);
  const callback = page.waitForRequest((r) => r.url().startsWith(site + '/callback?'));
  await page.locator('button[type=submit]').click();
  const params = new URL((await callback).url()).searchParams;
  assert.equal(params.get('state'), state);
  const response = await context.request.post(token_endpoint, {
    maxRedirects: 0,
    form: {
      ...fields,
      code_verifier: verifier,
      grant_type: 'authorization_code',
      code: params.get('code'),
    },
  });
  const token = (await response.json()).access_token;
  const claims = JSON.parse(Buffer.from(token.split('.')[1], 'base64url'));
  assert.equal(claims.sub, subject.subject);
  assert.equal(claims.iss, issuer);
  assert.equal(claims.owner, org);
  assert.deepEqual([claims.aud].flat(), [client]);
  assert.notEqual(client, subject.client);
  subject.other = token;
  await context.close();
  return { challenge };
}

async function probe({ target, actor, path, method, view, scope }) {
  const session = sessions.get(actor);
  let token = view === 'audience' ? session.other : session.access;
  if (view === 'renew') {
    stage = 'renew';
    const result = await session.page.request.post(session.issuer + '/api/login/oauth/access_token', {
      maxRedirects: 0,
      form: { grant_type: 'refresh_token', client_id: session.client, refresh_token: session.refresh },
    });
    assert(result.ok());
    const body = await result.json();
    token = body.access_token;
    assert.equal(JSON.parse(Buffer.from(token.split('.')[1], 'base64url')).sub, session.subject);
  }
  const receiver = sessions.get(target);
  const page = view === 'second' ? receiver.second : receiver.page;
  if (view === 'refresh') await page.reload();
  assert.equal(new URL(page.url()).origin, receiver.site);
  return page.evaluate(
    async ({ token, path, method, scope }) => {
      const res = await fetch(path, {
        method,
        headers: { Authorization: 'Bearer ' + token },
        redirect: 'error',
        cache: 'no-store',
      });
      const body = await res.text();
      const layer = res.headers.get('x-identity-decision') || 'edge';
      let payload = body === scope ? 'local' : !body ? 'none' : 'unexpected';
      if (layer === 'edge' && body && [401, 403].includes(res.status)) {
        const error = JSON.parse(body);
        const allowed = ['traceId', 'code', 'message', 'path', 'fields', 'timestamp'];
        if (
          Object.keys(error).every((k) => allowed.includes(k)) &&
          error.path === path &&
          error.code === (res.status === 401 ? 'UNAUTHORIZED' : 'FORBIDDEN') &&
          !error.fields &&
          !body.includes('pilot-')
        )
          payload = 'none';
      }
      return { code: res.status, layer, payload };
    },
    { token, path, method, scope },
  );
}

(async () => {
  browser = await chromium.launch({ headless: true });
  try {
    for await (const line of require('node:readline').createInterface({ input: process.stdin })) {
      const request = JSON.parse(line);
      stage = request.kind;
      const result =
        request.kind === 'login'
          ? await login(request)
          : request.kind === 'audience'
            ? await audience(request)
            : await probe(request);
      process.stdout.write(JSON.stringify(result) + '\n');
    }
  } catch {
    process.stdout.write(JSON.stringify({ error: stage }) + '\n');
    process.exitCode = 1;
  } finally {
    await browser.close();
  }
})();
