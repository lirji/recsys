import { test, expect, type Response } from '@playwright/test';
import { existsSync, writeFileSync } from 'node:fs';

const dir = process.env.RX_DIR!;
const issuer = process.env.CASDOOR_ISSUER!;
const app = process.env.RX_APP!;
function stage(value: string) {
  writeFileSync(dir + '/stage', value);
}

// 独立登录实例和网关，无路由替身。只在内存中保留回执重试需要的凭据和原始请求。
test('真实 PKCE 登录、归因、原号重试和撤权', async ({ page }) => {
  expect(/^http:\/\/127\.0\.0\.1:[1-9]\d{1,4}$/.test(issuer)).toBe(true);
  const reply = (path: string, method: string, kind?: string) =>
    page.waitForResponse(
      (r) =>
        r.url().startsWith(app + '/api/me/' + path) &&
        r.request().method() === method &&
        (!kind || r.request().postDataJSON()?.kind === kind),
      { timeout: 18000 },
    );
  async function accepted(res: Response, name: string) {
    stage(name + '-' + res.status());
    expect(res.ok()).toBe(true);
    return res.json();
  }
  stage('start');
  await page.goto('/me/feed');
  await page.locator('#oidc-tenant').fill(process.env.CASDOOR_ORG!);
  await page.getByRole('button', { name: '使用统一身份登录' }).click();
  stage('discovery');
  await page.waitForURL((url) => url.origin === issuer, { timeout: 12000 });
  const url = new URL(page.url());
  expect(url.searchParams.get('code_challenge_method')).toBe('S256');
  expect(url.searchParams.get('code_challenge')?.length).toBe(43);
  expect(url.searchParams.get('redirect_uri')).toBe(app + '/callback');
  stage('signin');
  await page.locator('input#username').fill(process.env.RX_LOGIN!);
  expect(new URL(page.url()).origin === issuer).toBe(true);
  await page.locator('input#password').fill(process.env.RX_PASS!);
  const login = reply('preferences', 'GET');
  const token = page.waitForResponse(
    (r) =>
      r.url().startsWith(issuer + '/api/login/oauth/access_token') &&
      r.request().method() === 'POST',
    { timeout: 15000 },
  );
  await page.locator('button[type=submit]').click();
  stage('callback');
  const exchange = await token;
  stage('exchange-' + exchange.status());
  expect(exchange.ok()).toBe(true);
  const params = new URLSearchParams(exchange.request().postData() ?? '');
  expect(params.has('code_verifier') && !params.has('client_secret')).toBe(true);
  const claims = JSON.parse(
    Buffer.from((await exchange.json()).access_token.split('.')[1], 'base64url').toString('utf8'),
  );
  const client = params.get('client_id');
  stage('subject');
  expect(claims.sub === process.env.RX_SUBJECT).toBe(true);
  stage('issuer');
  expect(claims.iss === issuer && claims.owner === process.env.CASDOOR_ORG).toBe(true);
  stage('audience');
  expect([claims.aud].flat().length === 1 && [claims.aud].flat()[0] === client).toBe(true);
  stage('client');
  expect(
    claims.azp + '-org-' + claims.owner === client && claims.tokenType === 'access-token',
  ).toBe(true);
  const prefs = await login;
  await accepted(prefs, 'preferences');
  await expect(page.getByRole('heading', { name: '为我推荐' })).toBeVisible();
  const delivery = reply('deliveries/', 'PUT');
  const visible = reply('receipts/', 'PUT', 'VISIBLE');
  await page.getByRole('button', { name: '获取推荐' }).click();
  const issued = await delivery;
  const view = await accepted(issued, 'delivery');
  expect(view.items.length).toBe(1);
  const card = page.getByRole('article');
  await expect(card.getByText('Night train')).toBeVisible();
  const seen = await accepted(await visible, 'visible');
  expect(seen.qualified && seen.exposureId === view.items[0].exposureId).toBe(true);
  const clicking = reply('receipts/', 'PUT', 'CLICK');
  await card.getByRole('button', { name: '查看详情' }).click();
  const click = await clicking;
  const receipt = await accepted(click, 'click');
  expect(receipt.qualified && receipt.exposureId === seen.exposureId).toBe(true);
  await expect(card.getByText('A test journey')).toBeVisible();
  stage('replay');
  const authorization = await click.request().headerValue('authorization');
  if (!authorization) throw new Error('缺少已登录状态');
  const tab = await page.context().newPage();
  await tab.goto('/login');
  const confirmed = await tab.evaluate(
    async ({ authorization, location, payload, original }) => {
      const headers = { authorization, 'content-type': 'application/json' };
      const res = await fetch(location, { method: 'PUT', headers, body: payload });
      const read = await fetch(location, { headers });
      const replay = await fetch(original, { headers });
      const anonymous = await fetch(original, { headers: { 'X-Internal-Auth': 'untrusted' } });
      return {
        ok: res.ok && read.ok && replay.ok,
        duplicate: await res.json(),
        lookup: await read.json(),
        same: (await replay.json()).deliveryId,
        anonymous: anonymous.status,
      };
    },
    {
      authorization,
      location: click.url(),
      payload: click.request().postData(),
      original: issued.url(),
    },
  );
  expect(confirmed.ok && confirmed.same === view.deliveryId).toBe(true);
  expect(confirmed.duplicate).toEqual(receipt);
  expect(confirmed.lookup).toEqual(receipt);
  expect([401, 403]).toContain(confirmed.anonymous);
  await tab.close();
  await page.bringToFront();
  // 只在独占目录暂存核账用业务号，Java 从同一交付逐项连到行为事实。
  writeFileSync(
    dir + '/ids.json',
    JSON.stringify({
      operation: view.operationId,
      delivery: view.deliveryId,
      exposure: seen.exposureId,
      visible: seen.receiptId,
      click: receipt.receiptId,
    }),
    { mode: 0o600 },
  );
  stage('other-identity');
  const browser = page.context().browser()!;
  const other = await browser.newContext({ baseURL: app });
  try {
    const guest = await other.newPage();
    await guest.goto('/me/feed');
    await guest.locator('#oidc-tenant').fill(process.env.CASDOOR_ORG!);
    await guest.getByRole('button', { name: '使用统一身份登录' }).click();
    await guest.waitForURL((url) => url.origin === issuer, { timeout: 12000 });
    await guest.locator('input#username').fill(process.env.RX_OTHER!);
    await guest.locator('input#password').fill(process.env.RX_OTHER_PASS!);
    const access = guest.waitForResponse((r) => r.url() === app + '/api/me/preferences', {
      timeout: 18000,
    });
    await guest.locator('button[type=submit]').click();
    const denied = await access;
    expect(denied.status()).toBe(403);
    const token = await denied.request().headerValue('authorization');
    if (!token || token === authorization) throw new Error('另一登录身份无效');
    const statuses = await guest.evaluate(
      async ({ authorization, delivery, receipt, body }) => {
        const headers = { authorization, 'content-type': 'application/json' };
        return [
          (await fetch(delivery, { headers })).status,
          (await fetch(receipt, { headers })).status,
          (await fetch(receipt, { headers, method: 'PUT', body })).status,
        ];
      },
      {
        authorization: token,
        delivery: issued.url(),
        receipt: click.url(),
        body: click.request().postData(),
      },
    );
    expect(statuses.every((code) => code === 403 || code === 404)).toBe(true);
    await expect(guest.getByRole('article')).toHaveCount(0);
  } finally {
    await other.close();
  }
  await page.bringToFront();
  stage('revoke');
  writeFileSync(dir + '/revoke', '');
  await expect.poll(() => existsSync(dir + '/revoked')).toBe(true);
  const denied = reply('deliveries/', 'PUT');
  await page.getByRole('button', { name: '换一批' }).click();
  const response = await denied;
  stage('denied-' + response.status());
  expect(response.status()).toBe(403);
  await expect(card).toHaveCount(0);
  await expect(page.getByText(/无权访问个人内容/)).toBeVisible();
  const old = await page.evaluate(
    async ({ authorization, url }) => (await fetch(url, { headers: { authorization } })).status,
    { authorization, url: issued.url() },
  );
  expect(old).toBe(403);
  stage('done');
  writeFileSync(dir + '/done', '');
});
