import { expect, test, screens } from '../e2e-extensions/fixture';

const one = { level: 'ERROR', source: 'service', ts: 1700000000000, message: '搜索服务响应异常' };
const two = { ...one, message: '推荐服务响应异常' };
const other = { ...one, level: 'WARN', source: 'latency', message: '延迟过高' };

test('同源多信号计数变化、诊断新读、筛选返回与失败时的未知状态', async ({ page }) => {
  let reads = 0,
    diagnoses = 0;
  let fail = false;
  await page.route('**/api/console/alerts', (route) => {
    reads++;
    return fail
      ? route.fulfill({ status: 503, json: { code: 'SERVICE_UNAVAILABLE' } })
      : route.fulfill({ json: reads === 1 ? [one, two, other] : [two, other] });
  });
  await page.route('**/api/console/diagnosis', (route) => {
    diagnoses++;
    return route.fulfill({
      json: {
        overall: 'FAIL',
        checkedAt: one.ts + 1000 * diagnoses,
        checks: [
          {
            key: 'service:rec',
            name: '推荐服务检查',
            detail: '核实第 ' + diagnoses + ' 次',
            status: 'FAIL',
          },
          { key: 'latency', name: '延迟检查', detail: '新时点', status: 'WARN' },
        ],
      },
    });
  });
  await page.goto('/alerts?tab=incidents');
  await expect(page.getByRole('tab', { name: '事件记录' })).toHaveCount(0);
  await expect(page.getByText(one.message)).toBeVisible();
  await expect(page.getByText(two.message)).toBeVisible();
  await page.getByText('全部来源', { exact: true }).click();
  await page
    .locator('.ant-select-item-option-content')
    .getByText('服务健康', { exact: true })
    .click();
  await page.getByText('全部级别', { exact: true }).click();
  await page.locator('.ant-select-item-option-content').getByText('ERROR', { exact: true }).click();
  await expect(page.getByText(other.message)).toHaveCount(0);
  await page.getByText('刷新告警').click();
  await expect(page.getByText(/ERROR 2 → 1/)).toBeVisible();
  await screens(page, 'alerts-delta');
  for (const n of [1, 2]) {
    await page.getByRole('link', { name: '查看诊断' }).click();
    expect(page.url()).not.toContain(encodeURIComponent(two.message));
    await expect(page.getByText('核实第 ' + n + ' 次')).toBeVisible();
    await expect(page.getByText('延迟检查')).toHaveCount(0);
    await expect(page.getByText(/信号时刻 /)).toBeVisible();
    await expect(page.getByText(/诊断时刻 /)).toBeVisible();
    if (n === 1) await screens(page, 'from-alert');
    await page.getByText('全部检查', { exact: true }).click();
    await expect(page.getByText('延迟检查')).toBeVisible();
    await page.getByRole('link', { name: '返回告警' }).click();
    await expect(page).toHaveURL(/alerts\?source=service&level=ERROR/);
    await expect(page.getByText(two.message)).toBeVisible();
    await expect(page.getByText(other.message)).toHaveCount(0);
  }
  expect(diagnoses).toBe(2);
  fail = true;
  await page.getByText('刷新告警').click();
  await expect(page.getByText('告警数未知')).toBeVisible();
  await expect(page.getByText(two.message)).toHaveCount(0);
  await expect(page.getByText(/当前已取得的信号未发现告警/)).toHaveCount(0);
});
