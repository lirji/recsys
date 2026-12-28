import { expect, screens, test } from './fixture';
import { liveSystem } from './evidence';

test('试点构建只发分桶数据，401 不清业务登录，隐藏与离开合并一次', async ({ page }) => {
  await liveSystem(page);
  const sent: Array<Record<string, unknown>[]> = [];
  const scripts: string[] = [];
  page.on('request', (r) => {
    if (r.resourceType() === 'script') scripts.push(r.url());
  });
  await page.route('**/api/recommend?*', (r) =>
    r.fulfill({
      status: 500,
      json: {
        code: 'INTERNAL_ERROR',
        traceId: 'b'.repeat(32),
        requestId: 'private-request',
        message: 'private-error',
      },
    }),
  );
  await page.route('**/api/console/experience/batches', (r) => {
    const request = r.request();
    expect(request.method()).toBe('POST');
    expect(request.headers()['authorization']).toMatch(/^Bearer fixture\./);
    expect(request.headers()['referer']).toBeUndefined();
    expect(request.headers()['cookie']).toBeUndefined();
    const body = request.postDataJSON();
    expect(Object.keys(body)).toEqual(['events']);
    sent.push(body.events);
    return r.fulfill({ status: 401, json: { code: 'UNAUTHORIZED' } });
  });
  let reads = 0;
  await page.route('**/api/console/experience/summary?*', (r) => {
    expect(new URL(r.request().url()).searchParams.get('window')).toBe('1h');
    if (++reads > 1) return r.fulfill({ status: 403, json: { code: 'FORBIDDEN' } });
    const fromMs = 1700000000000;
    const row = {
      build: 'console-2026.12',
      deviceClass: 'desktop',
      metric: 'LCP',
      valueBucket: 'lt2500',
      routeTemplate: '/advertiser/:id',
      count: 31,
      resultClass: 'ok',
    };
    return r.fulfill({
      json: {
        fromMs,
        toMs: fromMs + 3600000,
        rows: [
          row,
          {
            ...row,
            deviceClass: 'mobile',
            metric: 'http',
            valueBucket: 'lt500',
            count: 20,
            resultClass: 'server',
          },
          { ...row, metric: 'CLS', valueBucket: 'clsMid', count: 10 },
        ],
      },
    });
  });
  await page.goto('/recommend?userId=481516&q=private-input');
  await expect(page.getByRole('link', { name: '查看请求记录' })).toBeVisible();
  await expect.poll(() => scripts.filter((path) => path.includes('web-vitals')).length).toBe(1);
  await page.evaluate(() => {
    Object.defineProperty(document, 'visibilityState', { configurable: true, value: 'hidden' });
    document.dispatchEvent(new Event('visibilitychange'));
    window.dispatchEvent(new Event('pagehide'));
  });
  await expect.poll(() => sent.length).toBe(1);
  const expected = [
    'build',
    'deviceClass',
    'metric',
    'resultClass',
    'routeTemplate',
    'sampleRate',
    'valueBucket',
  ];
  expect(sent[0].length).toBeLessThanOrEqual(20);
  for (const event of sent[0]) {
    expect(Object.keys(event).sort()).toEqual(expected);
    expect(event).toMatchObject({
      build: 'fixture-v1',
      deviceClass: 'desktop',
      routeTemplate: '/recommend',
      sampleRate: 1,
    });
  }
  expect(JSON.stringify(sent)).not.toMatch(/private|481516|isolated|Bearer|bbbbbb/);
  expect(sent[0]).toContainEqual(
    expect.objectContaining({ metric: 'http', resultClass: 'server' }),
  );
  expect(sent[0]).toContainEqual(expect.objectContaining({ metric: 'firstRead' }));
  await page.evaluate(() => {
    Object.defineProperty(document, 'visibilityState', { configurable: true, value: 'visible' });
    document.dispatchEvent(new Event('visibilitychange'));
  });
  await page.getByRole('link', { name: '查看请求记录' }).click();
  await page
    .getByRole('dialog')
    .getByRole('button', { name: /close|关\s*闭/i })
    .first()
    .click();
  await page.getByRole('tab', { name: '前端体验' }).click();
  await expect(page.getByText('未获授权，已停止上传')).toBeVisible();
  await expect(page.getByLabel(/^当前身份/)).toBeVisible();
  const remote = page.getByRole('region', { name: '服务端聚合' });
  await expect(remote).toContainText('console-2026.12');
  await expect(remote).toContainText('CLS');
  await screens(page, 'experience-summary');
  await remote.getByText('重读聚合').click();
  await expect(remote.locator('.ant-alert')).toBeVisible();
  await expect(remote).not.toContainText('console-2026.12');
  await page.evaluate(() => window.dispatchEvent(new Event('pagehide')));
  expect(sent).toHaveLength(1);
});

test('无正文的接收回执可读，重复隐藏不再发同一批', async ({ page }) => {
  await liveSystem(page);
  let batches = 0;
  await page.route('**/api/recommend?*', (r) =>
    r.fulfill({ json: { userId: 1, scene: 'feed', items: [] } }),
  );
  await page.route('**/api/console/experience/batches', (r) => {
    batches++;
    const { events } = r.request().postDataJSON();
    expect(events).toContainEqual(
      expect.objectContaining({ routeTemplate: '/recommend', metric: 'http', resultClass: 'ok' }),
    );
    return r.fulfill({ status: 204 });
  });
  await page.route('**/api/console/experience/summary?*', (r) =>
    r.fulfill({ json: { fromMs: 1700000000000, toMs: 1700003600000, rows: [] } }),
  );
  await page.goto('/recommend');
  await page
    .getByText(/调试信息/)
    .first()
    .click();
  await page.getByRole('link', { name: '查看请求记录' }).click();
  await page.getByRole('dialog').waitFor();
  await page.keyboard.press('Escape');
  await page.getByRole('tab', { name: '前端体验' }).click();
  await expect(page.getByText('隐藏页面时尝试发送')).toBeVisible();
  await page.evaluate(() => window.dispatchEvent(new Event('pagehide')));
  await expect(page.getByText('上次批次已接收')).toBeVisible();
  await page.evaluate(() => window.dispatchEvent(new Event('pagehide')));
  await expect(page.getByLabel(/^当前身份/)).toBeVisible();
  expect(batches).toBe(1);
});

test.describe('普通用户不参与', () => {
  test.use({ role: 'USER' });
  test('不载入指标库、无传输、无聚合访问', async ({ page }) => {
    const assets: string[] = [];
    page.on('request', (req) => {
      if (req.resourceType() === 'script') assets.push(req.url());
    });
    await page.route('**/api/recommend?*', (route) =>
      route.fulfill({ json: { userId: 1, scene: 'feed', items: [] } }),
    );
    await page.goto('/recommend');
    await expect(page.getByText(/调试信息/).first()).toBeVisible();
    await page.evaluate(() => window.dispatchEvent(new Event('pagehide')));
    await page.goto('/observability?tab=experience');
    await expect(page.getByText('没有访问权限')).toBeVisible();
    expect(assets.filter((path) => path.includes('web-vitals'))).toEqual([]);
  });
});
