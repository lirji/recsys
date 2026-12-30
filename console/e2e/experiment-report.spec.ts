import { expect, test, screens } from '../e2e-extensions/fixture';

const fileName = 'ab-report-20261019.csv';
const table = {
  fileName,
  columns:
    'bucket impressions clicks ctr ctr_ci_low ctr_ci_high users lift_vs_base p_value significant cuped_status cuped_users cuped_covariate_coverage cuped_theta cuped_adjusted_ctr cuped_lift_vs_base cuped_se cuped_z cuped_p_value cuped_significant cuped_variance_reduction cuped_crossover_users'.split(
      ' ',
    ),
  rows: [
    'rank:A,10000,1000,0.1,0.09,0.11,500,,1,,applied,500,0.6,0.3,0.15,,0.03,0,1,,-0.05,3'.split(
      ',',
    ),
    'rank:B,10000,1200,0.12,0.11,0.13,500,0.2,0.001,true,applied,500,0.5,0.3,0.12,-0.2,0.04,-0.6,0.548506,false,-0.05,3'.split(
      ',',
    ),
    'rank:C,100,10,0.1,0.05,0.18,22,0,1,false,insufficient_users,22,0,0.3,0.98765,51,0,0,1,false,-0.05,3'.split(
      ',',
    ),
  ],
};

test('原始与 CUPED 保持独立，切换清理旧筛选，往返大盘保留文件和口径', async ({ page }) => {
  await page.route('**/api/console/report/index', (r) =>
    r.fulfill({ json: [{ fileName, modifiedAt: 10, timestamp: '20261019' }] }),
  );
  await page.route('**/api/console/report/file?*', (r) => r.fulfill({ json: table }));
  await page.goto('/reports/ab-report?sig=1&sort=lift');
  await page.getByText('CUPED 调整', { exact: true }).click();
  await expect(page).toHaveURL(/file=ab-report-20261019.csv&mode=cuped$/);
  await expect(page.getByText('调整后不显著')).toBeVisible();
  await expect(page.getByText('方差增加')).toBeVisible();
  await expect(page.getByText('本桶用户或协变量不足')).toBeVisible();
  await expect(page.getByText(/98\.765%|Wilson CI|仅显著/)).toHaveCount(0);
  await expect(page.getByText('-20.000%')).toBeVisible();
  await screens(page, 'cuped');
  await page.getByText('在桶对比大盘查看').click();
  await expect(page).toHaveURL(/bucket-board\?file=.*&mode=cuped$/);
  await expect(page.getByText('调整后不显著')).toBeVisible();
  await screens(page, 'cuped-board');
  await page.getByText(/原报表 ·/).click();
  await page.getByText('原始统计', { exact: true }).click();
  await expect(page.getByText(/Wilson CI/)).toBeVisible();
  await expect(page.getByText('调整后不显著')).toHaveCount(0);
});
test('旧五列、错文件与输入缺失都不借用另一口径', async ({ page }) => {
  const legacy = {
    fileName,
    columns: 'bucket impressions clicks ctr users'.split(' '),
    rows: [['A', '100', '1', '0.01', '2']],
  };
  await page.route('**/api/console/report/index', (r) =>
    r.fulfill({ json: [{ fileName, timestamp: '20261019' }] }),
  );
  await page.route('**/api/console/report/file?*', (r) => r.fulfill({ json: legacy }));
  await page.goto('/bucket-board?mode=cuped');
  await expect(page.getByText(/没有 CUPED/)).toBeVisible();
  await page.getByText('原始统计', { exact: true }).click();
  await expect(page.getByRole('switch', { name: '仅显著' })).toBeDisabled();
  await page.route('**/api/console/report/file?*', (r) =>
    r.fulfill({ json: { ...table, fileName: 'ab-report-other.csv' } }),
  );
  await page.goto('/reports/ab-report?mode=cuped');
  await expect(page.getByText('重试文件')).toBeVisible();
  await expect(page.getByText('调整后不显著')).toHaveCount(0);
});
test('广告实验分桶与广告位次、汇总隔离', async ({ page }) => {
  const name = 'ad-report-20261019.csv';
  await page.route('**/api/console/report/index', (r) =>
    r.fulfill({ json: [{ fileName: name, timestamp: '20261019' }] }),
  );
  await page.route('**/api/console/report/file?*', (r) =>
    r.fulfill({
      json: {
        fileName: name,
        columns: 'position impressions clicks conversions revenue ctr cvr ecpm avg_relevance'.split(
          ' ',
        ),
        rows: [
          '1,200,10,4,123,0.05,0.4,615,1'.split(','),
          'ALL,200,10,4,123,0.05,0.4,615,1'.split(','),
          'bucket:ad:reserve,70,3,0,21,0.043,0,300,'.split(','),
        ],
      },
    }),
  );
  await page.goto('/reports/ad-report');
  await expect(page.getByText('广告实验分桶')).toBeVisible();
  await expect(
    page.getByRole('table').getByText('bucket:ad:reserve', { exact: true }),
  ).toBeVisible();
  await screens(page, 'ad-bucket');
});
test('兼容模式在保存前复读目标层，冲突未确认零写，核对后仅提交原草稿', async ({ page }) => {
  let count = 0;
  let actual = 50;
  const writes: string[] = [];
  await page.route('**/api/console/report/index', (r) => r.fulfill({ json: [] }));
  await page.route('**/api/experiment', (r) => {
    if (++count === 2) actual = 42;
    return r.fulfill({
      json: {
        enabled: true,
        staticEnabled: true,
        staticLayers: { rank: { variants: { A: actual, B: 50 } } },
        overrides: {},
      },
    });
  });
  await page.route('**/api/experiment/*/*/weight?*', (r) => {
    writes.push(r.request().url());
    actual = Number(new URL(r.request().url()).searchParams.get('value'));
    return r.fulfill({ json: { ok: true } });
  });
  await page.goto('/experiment');
  const input = page.getByLabel('rank/A 权重');
  const save = page.getByRole('button', { name: /^保\s*存$/ });
  await input.fill('60');
  await save.click();
  await expect(page.getByText('rank 层配置已变化，草稿已保留')).toBeVisible();
  await expect(page.getByText('当前 42')).toBeVisible();
  await expect(input).toHaveValue('60');
  await expect(save).toBeDisabled();
  expect(writes).toHaveLength(0);
  await page.setViewportSize({ width: 390, height: 844 });
  const notice = page.getByText('rank 层配置已变化，草稿已保留');
  await expect.poll(() => notice.evaluate((n) => n.clientWidth)).toBeGreaterThan(165);
  await screens(page, 'experiment-conflict');
  await page.getByText('以当前配置继续编辑').click();
  await save.click();
  await expect(page.getByText(/已确认项与回读一致/)).toBeVisible();
  expect(writes).toHaveLength(1);
  expect(actual).toBe(60);
});

test('可见 CTR 只读一次全批计数，跨行摘要冲突时隐藏比率', async ({ page }) => {
  const fields =
    'bucket impressions clicks ctr users input_sha256 basis source policy_version window_state unique_visible unique_clicked visible_ctr start end horizon watermark sourceAccepted holesClosed'.split(
      ' ',
    );
  const shared = [
    'a'.repeat(64),
    'SANDBOX_VISIBLE',
    'SANDBOX',
    'v2',
    'MATURE',
    '4',
    '1',
    '0.25',
    '100',
    '200',
    '20',
    '220',
    '4',
    'true',
  ];
  const rows = [
    ['v1', '3', '1', '0.3333333333333333', '2', ...shared],
    ['onnx', '1', '0', '0.0', '1', ...shared],
  ];
  await page.route('**/api/console/report/index', (r) =>
    r.fulfill({ json: [{ fileName, modifiedAt: 10, timestamp: '20261019' }] }),
  );
  await page.route('**/api/console/report/file?*', (r) =>
    r.fulfill({ json: { fileName, columns: fields, rows } }),
  );
  await page.goto('/reports/ab-report');
  await expect(page.getByText(/沙箱可见 · 全批可见 CTR 25.00%/)).toBeVisible();
  await screens(page, 'visible-batch');
  await page.getByText('在桶对比大盘查看').click();
  await expect(page.getByText(/1 次点击 \/ 4 次可见曝光/)).toBeVisible();
  rows[1][5] = 'b'.repeat(64);
  await page.reload();
  await expect(page.getByText(/证据不完整/)).toBeVisible();
  await expect(page.getByText(/25\.00%|33\.333%/)).toHaveCount(0);
  await screens(page, 'visible-conflict');
});
