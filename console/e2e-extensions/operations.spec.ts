import { test, expect, screens } from './fixture';

test('质量中心保留文件筛选，区分零值与缺口', async ({ page }) => {
  const fileName = 'data-quality-20270101-000000.csv';
  await page.route('**/api/console/report/index', (r) =>
    r.fulfill({
      json: [
        {
          fileName,
          category: 'data-quality',
          timestamp: '20270101-000000',
          modifiedAt: 1798761600000,
          sizeBytes: 300,
        },
      ],
    }),
  );
  await page.route('**/api/console/report/file?*', (r) =>
    r.fulfill({
      json: {
        fileName,
        category: 'data-quality',
        columns: ['metric', 'value'],
        rows: [
          ['check_embedding_status', 'FAILED'],
          ['check_category_status', 'NO_DATA'],
          ['missing_count', '0'],
          ['sample_count', '10'],
          ['rule_version', 'behavior-v1'],
          ['cutoff_ms', '1577836800000'],
          ['max_age_minutes', '60'],
        ],
      },
    }),
  );
  await page.goto('/data-quality?q=202701');
  await expect(page.getByText('检查失败').first()).toBeVisible({ timeout: 4000 });
  await expect(page.getByText('0.00%', { exact: true })).toBeVisible();
  await expect(page.getByText('未检查', { exact: true }).first()).toBeVisible();
  await expect(page.getByText('已过期 · 时限 60 分钟')).toBeVisible();
  await screens(page, 'quality');
  await page.getByRole('link', { name: '查看原表' }).click();
  await expect(page.getByText('明细').first()).toBeVisible();
  await screens(page, 'report-quality');
  await page.goBack();
  await expect(page.getByPlaceholder('筛选文件名')).toHaveValue('202701');
});

test('实例未加载、Redis 中断和恢复后实际读取独立核验', async ({ page }) => {
  let loaded = false;
  await page.route('**/api/console/system/ops', (r) =>
    r.fulfill({ json: { redisAvailable: false, tuning: {}, jobs: [] } }),
  );
  await page.route('**/api/console/operations/tuning-history', (r) =>
    r.fulfill({
      json: {
        instance: 'engine-boot-1',
        checkedAt: 1798761600500,
        available: loaded,
        snapshots: loaded
          ? [
              {
                at: 1798761600000,
                fields: [
                  {
                    field: 'fusion.pop-debias.beta',
                    baseline: '0.15',
                    effective: '0.75',
                    source: 'REDIS',
                  },
                ],
              },
            ]
          : [],
      },
    }),
  );
  await page.goto('/ops?tab=tuning');
  await expect(page.getByText(/实例尚未加载/)).toBeVisible();
  await expect(page.getByText('运行配置未知')).toBeVisible();
  loaded = true;
  await page.getByText('刷新实例').click();
  await expect(page.getByText('0.75')).toBeVisible();
  await screens(page, 'tuning');
});

test('报表索引按类型与更新日筛选，质量中心空、失败与撤权', async ({ page }) => {
  let status = 200;
  const fileName = 'data-quality-' + 'v'.repeat(90) + '.csv';
  let rows = [
    {
      fileName,
      category: 'data-quality',
      timestamp: 'v1',
      modifiedAt: 1798761600000,
      sizeBytes: 321,
    },
  ];
  await page.route('**/api/console/report/index', (r) => r.fulfill({ status, json: rows }));
  await page.goto('/reports?category=data-quality&date=2027-01-01');
  await expect(page.getByText(fileName)).toBeVisible();
  await screens(page, 'reports-index');
  rows = [];
  await page.goto('/data-quality');
  await expect(page.getByText(/未发现可读/)).toBeVisible();
  status = 503;
  await page.getByText('刷新目录').click();
  await expect(page.getByText('重新读取')).toBeVisible();
  status = 403;
  await page.getByText('重新读取').click();
  await expect(page.getByRole('alert')).toBeVisible();
  await expect(page.getByText(fileName)).toHaveCount(0);
});

test.describe('业务用户', () => {
  test.use({ role: 'USER' });
  test('不读取质量数据', async ({ page }) => {
    await page.goto('/data-quality');
    await expect(page.getByText('数据质量中心')).toHaveCount(0);
  });
});
