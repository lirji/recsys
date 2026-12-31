// 只接受本轮隔离环境，令牌和登录表单均不进入输出。
const { chromium } = require('../console/node_modules/playwright');
const fs = require('node:fs');
const path = require('node:path');
const assert = require('node:assert/strict');
let stage = 'setup';

async function verify() {
  const account = JSON.parse(fs.readFileSync(process.env.PROBE_LOGIN_FILE, 'utf8'));
  const item = JSON.parse(fs.readFileSync(0, 'utf8'));
  const gateway = 'http://127.0.0.1:' + process.env.GATEWAY_PORT;
  const { issuer, origin } = account;
  for (const url of [gateway, issuer, origin]) {
    assert.match(url, /^http:\/\/127\.0\.0\.1:[1-9]\d{0,4}$/);
    assert.equal(new URL(url).origin, url);
  }
  const browser = await chromium.launch({ args: [
    '--host-resolver-rules=MAP * ~NOTFOUND, EXCLUDE 127.0.0.1',
    '--no-proxy-server', '--disable-background-networking',
  ] });
  // 同一回环主机的不同端口会共享 Cookie，给网关独立上下文以验证仅凭 Bearer 授权。
  try {
    const api = (await browser.newContext()).request;
    const page = await browser.newPage();
    page.setDefaultTimeout(15000);
    stage = 'login';
    await page.goto(origin + '/login');
    await page.locator('#oidc-tenant').fill(account.org);
    await page.getByRole('button', { name: '使用统一身份登录' }).click();
    await page.waitForURL(url => url.origin === issuer, { waitUntil: 'commit' });
    const params = new URL(page.url()).searchParams;
    assert.equal(params.get('code_challenge_method'), 'S256');
    assert.equal(params.get('redirect_uri'), origin + '/callback');
    stage = 'signin';
    await page.locator('input#username').fill(account.login);
    assert.equal(new URL(page.url()).origin, issuer);
    await page.locator('input#password').fill(account.password);
    const [exchange] = await Promise.all([
      page.waitForResponse(r => r.url().startsWith(issuer + '/api/login/oauth/access_token')
        && r.request().method() === 'POST'),
      page.locator('button[type=submit]').click(),
    ]);
    stage = 'exchange';
    assert(exchange.ok());
    const body = new URLSearchParams(exchange.request().postData());
    assert(body.get('code_verifier') && !body.has('client_secret'));
    const token = (await exchange.json()).access_token;
    const claims = JSON.parse(Buffer.from(token.split('.')[1], 'base64url').toString());
    assert.equal(claims.sub, account.subject);
    assert.equal(claims.iss, issuer);
    assert.equal(claims.owner, account.org);
    const data = { ...item, action: 'CLICK', value: 1, ts: Date.now(), scene: 'feed', bucket: 'untrusted' };
    async function post(name, auth, expected) {
      stage = name;
      const response = await api.post(gateway + '/api/behavior', {
        data, maxRedirects: 0, headers: auth ? { Authorization: 'Bearer ' + token } : {},
      });
      stage += '-' + response.status();
      assert.equal(response.status(), expected);
      if (auth) assert.equal((await response.json()).ok, true);
    }
    await post('anonymous', false, 401);
    const start = performance.now();
    await post('click', true, 200);
    const accepted = performance.now();
    const ready = process.env.PROBE_PROJECTION;
    if (ready) {
      stage = 'projection';
      fs.writeFileSync(path.join(path.dirname(ready), 'click-accepted'), '', { flag: 'wx' });
      while (!fs.existsSync(ready)) {
        assert(performance.now() - accepted < 45000);
        await new Promise(resolve => setTimeout(resolve, 20));
      }
    }
    const refresh = performance.now();
    stage = 'refresh';
    const response = await api.get(gateway + '/api/recommend?userId=' + item.userId + '&size=3',
      { maxRedirects: 0 });
    assert.equal(response.status(), 200);
    const next = await response.json();
    const end = performance.now();
    await post('retry', true, 200);
    process.stdout.write(JSON.stringify({ page: next, clickMs: Math.round(accepted - start), projectionMs: Math.round(refresh - accepted),
      refreshMs: Math.round(end - refresh) }));
  } finally {
    await browser.close();
  }
}

verify().catch(() => {
  console.error('GATEWAY_CLICK failed at ' + stage);
  process.exitCode = 1;
});
