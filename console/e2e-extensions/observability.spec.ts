import { expect, screens, test } from './fixture';
import { liveSystem, traceId } from './evidence';

test('完整追踪需主动查询，未留存可重试，服务端截断和并行时长独立呈现', async ({ page }) => {
  await liveSystem(page);
  let reads = 0;
  await page.route('**/api/recommend?*', (route) =>
    route.fulfill({ json: { userId: 1, scene: 'feed', traceId, items: [] } }),
  );
  await page.route('**/api/console/traces/' + traceId, (route) => {
    reads++;
    // Playwright 路由会改写 WebKit 缓存头。真实请求头由 trace-cache.spec.ts 在接收端断言。
    if (reads === 5) return route.fulfill({ status: 403, json: { code: 'FORBIDDEN' } });
    if (reads === 1) return route.fulfill({ status: 404, json: { code: 'NOT_FOUND' } });
    const span = (id: string, parent: string | null, start: number, duration: number) => ({
      spanId: id.repeat(16),
      parentId: parent?.repeat(16) ?? null,
      startOffsetUs: start,
      durationUs: duration,
      operation: id === '1' ? 'GET /api/recommend' : 'fetchItems',
      service: id === '1' ? 'gateway' : 'engine',
      status: id === '2' ? 'ERROR' : 'OK',
      ...(reads === 2 ? { extras: { sql: 'internal-secret' } } : {}),
    });
    return route.fulfill({
      json: {
        traceId,
        rootStartMs: 1700000000000,
        durationUs: 50000,
        truncated: reads === 2,
        spans: [
          span('1', null, 0, 50000),
          span('2', '1', 2000, 45000),
          span('3', '1', 5000, 40000),
        ],
      },
    });
  });
  await page.goto('/recommend');
  await page
    .getByText(/调试信息/)
    .first()
    .click();
  await page.getByRole('link', { name: '查看请求记录' }).click();
  const drawer = page.getByRole('dialog');
  await expect(drawer).toContainText(traceId);
  expect(reads).toBe(0);
  await drawer.getByRole('button', { name: '查询调用树' }).click();
  await expect(drawer).toContainText('未查到调用树');
  await drawer.getByRole('button', { name: '重试读取' }).click();
  await expect(drawer).toContainText('3 个调用段 · 总时长 50 ms');
  await expect(drawer).toContainText('服务端已截断');
  await expect(drawer).toContainText('最长单段 gateway · 50 ms');
  await expect(drawer).toContainText('错误段 1');
  await expect(drawer).not.toContainText('internal-secret');
  expect(reads).toBe(2);
  await expect(drawer.getByRole('button', { name: '收起调用树' })).toBeFocused();
  await screens(page, 'trace');
  await drawer.getByRole('button', { name: '收起调用树' }).click();
  await expect(drawer).not.toContainText('服务端已截断');
  await drawer.getByRole('button', { name: '查询调用树' }).click();
  await expect(drawer).toContainText('3 个调用段 · 总时长 50 ms');
  await expect(drawer).not.toContainText('服务端已截断');
  expect(reads).toBe(3);
  await drawer.getByRole('button', { name: '重新核验并分析' }).click();
  await expect(drawer).toContainText('单次请求分析');
  await expect(drawer).toContainText('5 ms 未被直接子调用覆盖');
  await expect(drawer).toContainText('错误段 2222222222222222');
  expect(reads).toBe(4);
  let checks = 0;
  await page.route('**/api/console/traces/' + traceId + '/evidence', (route) =>
    route.fulfill({
      json: {
        traceId,
        rootStartMs: 1700000000000,
        fromMs: 1699999100000,
        toMs: 1700000000000,
        service: 'recommendation',
        release: { atMs: 1699999000000, version: 'v3' },
        peakQps: 7,
        peakErrorRate: checks++ ? 2 : 0.02,
      },
    }),
  );
  const check = drawer.getByRole('button', { name: '核对同期指标与发布记录' });
  await check.click();
  await expect(drawer).toContainText('错误率峰值 2%');
  await screens(page, 'assistant');
  await check.click();
  await expect(drawer).toContainText('同期证据不足');
  await expect(drawer).not.toContainText('最后发布 v3');
  await drawer.getByRole('button', { name: '重新核验并分析' }).click();
  await expect(drawer).toContainText('FORBIDDEN');
  await expect(drawer).not.toContainText('单次请求分析');
  expect(reads).toBe(5);
  await page.keyboard.press('Escape');
  await expect(drawer).toHaveCount(0);
});
// 分开文档生命周期。启用试点上报时，整页跳转可能合法触发上一份文档的批次发送。
for (const [label, candidate] of [
  ['短标识', '12345678'],
  ['全零标识', '0'.repeat(32)],
]) {
  test(label + '不开放调用树查询', async ({ page }) => {
    await liveSystem(page);
    let reads = 0;
    await page.route('**/api/recommend?*', (route) => {
      reads++;
      return route.fulfill({
        json: { userId: 1, scene: 'feed', items: [], traceId: candidate },
      });
    });
    await page.goto('/recommend');
    await page
      .getByText(/调试信息/)
      .first()
      .click();
    await page.getByRole('link', { name: '查看请求记录' }).click();
    await expect(page.getByRole('dialog')).toContainText('无可查询的分布式追踪标识');
    await expect(page.getByRole('button', { name: '查询调用树' })).toHaveCount(0);
    expect(reads).toBe(1);
  });
}

test('窗口冻结、时点跳转与返回、迟到结果和 403 失败隐藏旧值', async ({ page }) => {
  const samples: URLSearchParams[] = [];
  let release!: () => void;
  const delay = new Promise<void>((ok) => {
    release = ok;
  });
  let forbidden = false;
  await page.route('**/api/console/system/series?*', async (route) => {
    const query = new URL(route.request().url()).searchParams;
    samples.push(query);
    const fromMs = Number(query.get('fromMs'));
    const toMs = Number(query.get('toMs'));
    const first = toMs - fromMs === 900000;
    if (first) await delay;
    if (forbidden) return route.fulfill({ status: 403, json: { code: 'FORBIDDEN' } });
    const stepSec = (toMs - fromMs) / 6000;
    const points = [0, 1, 2, 4, 5, 6].map((i) => ({
      atMs: fromMs + i * stepSec * 1000,
      value: i === 5 ? null : i * 7,
    }));
    await route.fulfill({
      json: {
        fromMs,
        toMs,
        stepSec,
        metric: 'p99',
        service: 'recommendation',
        unit: 'ms',
        coverage: 0.72,
        source: first ? 'stale' : 'prometheus',
        points,
        releases: [{ atMs: fromMs + 4000, version: 'v4' }],
        slo: { target: 0.95, good: 90, eligible: 100, fromMs, toMs },
      },
    });
  });
  await page.route('**/api/console/alerts', (route) => route.fulfill({ json: [] }));
  await page.route('**/api/console/incidents?*', (route) =>
    route.fulfill({ json: { items: [], nextCursor: null } }),
  );
  const end = 1700000000000;
  await page.goto('/observability?tab=history&end=' + end);
  await expect.poll(() => samples.length).toBe(1);
  await page.getByText('15 分钟', { exact: true }).click();
  await page.getByText('1 小时', { exact: true }).click();
  await expect(page.getByText(/来源 prometheus/)).toBeVisible();
  release();
  expect(samples).toHaveLength(2);
  expect(Number(samples[1].get('toMs'))).toBe(end);
  await expect(page.getByText('超支')).toBeVisible();
  await expect(page.getByText(/缺测 2 \/ 7/)).toBeVisible();
  await expect(page.getByText(/来源 stale/)).toHaveCount(0);
  const chart = page.getByRole('img', { name: /趋势，5 个有效点/ });
  await chart.locator('rect').first().click();
  const point = String(end - 3600000);
  await expect(page).toHaveURL(new RegExp('atMs=' + point));
  await expect(page.getByText('已选中')).toBeVisible();
  await screens(page, 'series');
  await page.getByRole('link', { name: '查看同一窗口的事件' }).click();
  await expect(page).toHaveURL(/\/alerts\?/);
  const params = Object.fromEntries(new URL(page.url()).searchParams);
  expect(params).toMatchObject({
    tab: 'incidents',
    fromMs: point,
    toMs: String(end),
    source: 'latency',
    atMs: point,
  });
  await page.goBack();
  await expect(page.getByText('已选中')).toBeVisible();
  expect(samples.at(-1)?.toString()).toEqual(samples[1].toString());
  forbidden = true;
  await page.getByRole('button', { name: '重读当前窗口' }).click();
  await expect(page.getByText(/来源 prometheus/)).toHaveCount(0);
  await expect(page.getByText('超支')).toHaveCount(0);
  await expect(page.getByRole('region', { name: '历史指标' }).locator('.ant-alert')).toBeVisible();
});
