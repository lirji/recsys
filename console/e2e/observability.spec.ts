import { expect, screens, test } from '../e2e-extensions/fixture';
import { liveSystem, traceId } from '../e2e-extensions/evidence';

test('对比台相同 trace 精确定位两次请求，刷新后不复用旧关联', async ({ page }) => {
  await liveSystem(page);
  let reads = 0;
  await page.route('**/api/recommend?*', (route) => {
    const query = new URL(route.request().url()).searchParams;
    reads++;
    return route.fulfill({
      json: {
        userId: 1,
        scene: 'feed',
        items: [],
        traceId,
        requestId: 'compare-' + query.get('rankStrategy'),
      },
    });
  });
  await page.goto('/strategy-lab');
  for (const [side, rank] of [
    ['A', 'onnx'],
    ['B', 'din'],
  ]) {
    await page.getByRole('link', { name: '核对 ' + side + ' 请求' }).click();
    const drawer = page.getByRole('dialog');
    await expect(drawer).toContainText('compare-' + rank);
    await expect(drawer).toContainText(traceId);
    await expect(drawer.getByText('查询调用树')).toHaveCount(0);
    await expect(page).toHaveURL(/\/observability$/);
    const state = await page.evaluate(() => history.state.usr);
    expect(Object.keys(state)).toEqual(['record']);
    expect(state.record).not.toContain(traceId);
    expect(state.record).not.toContain('compare');
    if (side === 'A') await page.goBack();
  }
  expect(reads).toBe(2);
  await page.reload();
  await expect(page.getByRole('dialog')).toContainText('该记录已清空或过期');
});
test('错误无 trace 以及广告 DTO 变换后仅有 requestId 仍可核对', async ({ page }) => {
  await liveSystem(page);
  await page.route('**/api/recommend?*', (route) =>
    route.fulfill({
      status: 503,
      json: {
        code: 'SERVICE_UNAVAILABLE',
        requestId: 'read-error',
        message: 'internal-secret',
      },
    }),
  );
  await page.route('**/api/search-ads?*', (route) =>
    route.fulfill({ json: { userId: 1, requestId: 'ad-success', ads: [] } }),
  );
  for (const path of ['/recommend', '/search-ads']) {
    await page.goto(path);
    if (path === '/search-ads') await page.getByText('检索广告').click();
    if (path === '/search-ads')
      await page
        .getByText(/调试信息/)
        .first()
        .click();
    await page.getByRole('link', { name: '查看请求记录' }).click();
    const drawer = page.getByRole('dialog');
    await expect(drawer).toContainText(path === '/recommend' ? 'read-error' : 'ad-success');
    await expect(drawer).not.toContainText('internal-secret');
    await expect(drawer).toContainText('无可查询的分布式追踪标识');
  }
});
test('本页采样去重且读取失败保留断点，暂停和清空不影响服务指标', async ({ page }) => {
  const reads = await liveSystem(page);
  await page.goto('/observability?tab=history');
  await expect(page.getByText(/1 \/ 2 在线/)).toBeVisible();
  await expect(page.getByRole('tab', { name: '历史与目标' })).toHaveCount(0);
  await page.getByRole('button', { name: /本页采样 · 1 / }).click();
  await page.getByRole('button', { name: '暂停记录' }).click();
  await page.getByRole('button', { name: /清\s*空/ }).click();
  const refresh = page.getByRole('button', { name: /刷\s*新/ });
  await refresh.click();
  await expect.poll(reads).toBe(2);
  await expect(page.getByText(/本页采样 · 1 /)).toBeVisible();
  await refresh.click();
  await expect(page.getByText(/读取失败 · 上次读取/)).toBeVisible();
  await expect(page.getByText(/本页采样 · 2 /)).toBeVisible();
  await expect(page.getByText(/尚无请求/)).toBeVisible();
  await page.getByRole('button', { name: '恢复记录' }).click();
  await refresh.click();
  await expect(page.getByText(/本页采样 · 3 /)).toBeVisible();
  const chart = page.getByRole('img', { name: /推荐 P99 趋势，2 个有效点/ });
  await expect(chart.locator('path')).toHaveAttribute('d', /^M[^L]+M[^L]+$/);
  await expect(page.getByText(/2 \/ 2 条/)).toBeVisible();
  await screens(page, 'live-samples');
  await page.getByLabel('查找请求').fill('实时指标');
  await expect(page.getByText(/1 \/ 2 条/)).toBeVisible();
});
