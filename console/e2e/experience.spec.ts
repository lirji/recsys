import { expect, screens, test } from '../e2e-extensions/fixture';
import { liveSystem } from '../e2e-extensions/evidence';

test('默认只保留本地体验分布，路径切换、请求失败、暂停与清空相互一致', async ({ page }) => {
  await liveSystem(page);
  const assets: string[] = [];
  page.on('request', (req) => {
    if (req.resourceType() === 'script') assets.push(req.url());
  });
  await page.route('**/api/recommend?*', (r) =>
    r.fulfill({ json: { userId: 1, scene: 'feed', items: [], requestId: 'private-ref' } }),
  );
  await page.route('**/api/console/alerts', (r) =>
    r.fulfill({ status: 503, json: { code: 'SERVICE_UNAVAILABLE' } }),
  );
  await page.goto('/recommend?userId=1&q=private');
  await expect(page.getByText(/调试信息/).first()).toBeVisible();
  const nav = page.getByRole('navigation', { name: '主导航' });
  await nav.getByText('平台运维', { exact: true }).click();
  await nav.getByText('告警面板', { exact: true }).click();
  await expect(page.getByRole('button', { name: /重\s*试/ })).toBeVisible();
  await nav.getByText('链路观测', { exact: true }).click();
  await page.getByRole('tab', { name: '前端体验' }).click();
  const local = page.getByRole('region', { name: '本地体验' });
  await expect(local).toContainText('未启用上传');
  await expect(local).toContainText('HTTP 5xx');
  await expect(local.getByText('站内切换', { exact: true })).toBeVisible();
  await expect(local).toContainText('1 / 2');
  await expect(local).not.toContainText('private');
  await expect(local).not.toContainText('/observability');
  await expect(page.getByText('服务端聚合')).toHaveCount(0);
  await screens(page, 'experience');
  await local.getByText('全部路由').click();
  await page
    .locator('.ant-select-item-option-content')
    .getByText('/alerts', { exact: true })
    .click();
  await expect(local).not.toContainText('/recommend');
  await local.getByText('清除筛选').click();
  await local.getByText('暂停记录').click();
  await local.getByText('清空请求与体验').click();
  await expect(local).toContainText('暂未收到样本');
  await page.getByRole('tab', { name: '实时与请求' }).click();
  await expect(page.getByText('恢复记录')).toBeVisible();
  await expect(page.getByText(/尚无请求/)).toBeVisible();
  await page.evaluate(() => window.dispatchEvent(new Event('pagehide')));
  expect(assets.filter((path) => path.includes('web-vitals'))).toEqual([]);
});
