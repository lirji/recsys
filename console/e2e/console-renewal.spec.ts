import { expect, test, type Page } from '@playwright/test';

async function fixture(page: Page, role = 'ADMIN') {
  await page.addInitScript((role) => {
    localStorage.setItem('recsys_username', 'operator');
    localStorage.setItem('recsys_token', 'isolated');
    localStorage.setItem('recsys_roles', JSON.stringify([role]));
  }, role);
  await page.route('**/api/**', (r) =>
    r.fulfill({ status: 503, json: { code: 'SERVICE_UNAVAILABLE' } }),
  );
}

test('同参重跑、物料独立恢复、追踪返回不重放', async ({ page }) => {
  await fixture(page);
  let runs = 0,
    lookups = 0;
  const traceId = '0123456789abcdef0123456789abcdef';
  await page.route('**/api/recommend?*', (r) => {
    runs++;
    return r.fulfill({
      json: {
        userId: 1,
        scene: 'feed',
        traceId,
        items: [{ itemId: 7, score: 1, recallFrom: ['HOT'], reason: '标题测试' }],
      },
    });
  });
  await page.route('**/api/console/items?*', (r) =>
    ++lookups === 1
      ? r.fulfill({ status: 503, json: {} })
      : r.fulfill({ json: [{ itemId: 7, title: '恢复的物料' }] }),
  );
  await page.goto('/recommend?size=-2&userId=1');
  await page.getByText('仅重查标题').click();
  await expect(page.getByText('恢复的物料')).toBeVisible();
  expect(runs).toBe(1);
  await page.getByText('获取推荐').click();
  await expect(page.getByText('历史 (2)')).toBeVisible();
  await page.getByText('调试信息', { exact: false }).first().click();
  await page.getByText('查看请求记录').click();
  await expect(page.getByRole('dialog')).toContainText(traceId);
  await expect(page.getByRole('dialog')).toContainText('浏览器耗时');
  await page.goBack();
  await expect(page.getByText('恢复的物料')).toBeVisible();
  expect(runs).toBe(2);
  await expect(page.getByText("历史 (2)")).toBeVisible();
  expect(lookups).toBe(2);
});

test('广告回传锁定请求和精确 ID，重复事件不显示新增', async ({ page }) => {
  await fixture(page);
  const writes: URL[] = [];
  const ad = {
    itemId: 7,
    advertiserId: 1,
    title: '广告测试',
    position: 1,
    adId: 9007199254740992,
    channel: 'KW_EXACT',
    bidType: 'CPC',
    ecpm: 1,
    chargedPrice: 1,
  };
  await page.route('**/api/search-ads?*', (r) =>
    r.fulfill({
      json: {
        requestId: 'r-1',
        userId: 1,
        ads: [ad, { ...ad, position: 2, adIdText: '9007199254740993' }],
      },
    }),
  );
  await page.route('**/api/ad/**', (r) => {
    writes.push(new URL(r.request().url()));
    return r.fulfill({ json: false });
  });
  await page.goto('/search-ads');
  await expect(page.getByText(/缺少精确标识/)).toHaveCount(1);
  const uid = page.getByLabel('调试用户', { exact: true });
  const convert = page.getByRole('button', { name: /^转\s*化$/ });
  await uid.fill('2');
  await expect(convert).toBeDisabled();
  expect(writes).toHaveLength(0);
  await uid.fill('1');
  await convert.click();
  await page.getByText('确认回传', { exact: true }).click();
  await expect(page.getByText(/接口已接收/)).toBeVisible();
  await expect(convert).toBeDisabled();
  expect(Object.fromEntries(writes[0].searchParams)).toEqual({
    userId: '1',
    requestId: 'r-1',
    adId: '9007199254740993',
  });
  await page.getByRole('button', { name: 'outcome' }).click();
  await page
    .getByRole('tooltip', { name: /确认回传outcome/ })
    .getByText('确认回传', { exact: true })
    .click();
  await expect(page.getByText(/重复事件，未新增/)).toBeVisible();
  expect(writes).toHaveLength(2);
});

test('普通用户不能读取观测页或发起指标请求', async ({ page }) => {
  await fixture(page, 'USER');
  let calls = 0;
  page.on('request', (r) => {
    if (r.url().includes('/api/')) calls++;
  });
  await page.goto('/observability');
  await expect(page.getByText('没有访问权限')).toBeVisible();
  expect(calls).toBe(0);
});
test('窄屏直入和桌面往返，导航与身份可达', async ({ page }) => {
  await fixture(page);
  await page.setViewportSize({ width: 390, height: 844 });
  await page.goto('/recommend');
  await expect(page.getByText('本次请求', { exact: false })).toBeVisible();
  await page.getByLabel('展开菜单').click();
  await expect(page.getByRole('dialog')).toBeVisible();
  await page.keyboard.press('Escape');
  await expect(page.getByRole('dialog')).toBeHidden();
  for (const width of [390, 767, 768, 991, 992, 1440, 390]) {
    await page.setViewportSize({ width, height: 844 });
    await expect(page.locator('.shell-sider')).toHaveCount(width >= 992 ? 1 : 0);
    await expect
      .poll(() => page.evaluate(() => document.documentElement.scrollWidth))
      .toBeLessThanOrEqual(width);
    await expect(page.getByLabel(/^当前身份/)).toBeInViewport({ ratio: 1 });
  }
});

test('告警读取失败时数量未知，恢复后才能显示空结果', async ({ page }) => {
  await fixture(page);
  await page.goto('/alerts');
  await expect(page.getByText('告警数未知')).toBeVisible();
  await expect(page.locator('main .ant-badge-count')).toHaveCount(0);
  await page.route('**/api/console/alerts', (r) => r.fulfill({ json: [] }));
  await page.getByRole('button', { name: /重\s*试/ }).click();
  await expect(page.getByText('当前已取得的信号未发现告警')).toBeVisible();
});

test('索引故障、文件错链与文件失败互斥，未知文件零读取', async ({ page }) => {
  await fixture(page);
  const reads: string[] = [];
  const name = 'ab-report-t.csv';
  await page.route('**/api/console/report/file?*', (r) => {
    reads.push(new URL(r.request().url()).searchParams.get('name')!);
    return r.fulfill({ status: 503, json: { code: 'SERVICE_UNAVAILABLE' } });
  });
  await page.goto('/reports/ab-report?file=missing.csv');
  await expect(page.getByText('重试索引')).toBeVisible();
  await expect(page.getByText(/文件不在当前分类索引|该分类暂无报表文件/)).toHaveCount(0);
  await page.route('**/api/console/report/index', (r) =>
    r.fulfill({ json: [{ fileName: name, timestamp: 't', modifiedAt: 123 }] }),
  );
  await page.getByText('重试索引').click();
  await expect(page.getByText(/文件不在当前分类索引/)).toBeVisible();
  await expect(page.getByText('该分类暂无报表文件')).toHaveCount(0);
  expect(reads).toEqual([]);
  await page.goto('/reports/ab-report?file=' + name);
  await expect(page.getByText('重试文件')).toBeVisible();
  expect(new Set(reads)).toEqual(new Set([name]));
});

test('原报表与大盘保留同一个历史文件，非显著大值不混入显著胜出结论', async ({ page }) => {
  await fixture(page);
  const fileName = 'ab-report-20260901.csv';
  const reads: string[] = [];
  await page.route('**/api/console/report/index', (r) =>
    r.fulfill({
      json: [
        { fileName: 'ab-report-20260902.csv', timestamp: '20260902', modifiedAt: 2 },
        { fileName, timestamp: '20260901', modifiedAt: 1 },
      ],
    }),
  );
  await page.route('**/api/console/report/file?*', (r) => {
    reads.push(new URL(r.request().url()).searchParams.get('name')!);
    return r.fulfill({
      json: {
        fileName,
        columns:
          'bucket impressions clicks ctr ctr_ci_low ctr_ci_high users lift_vs_base p_value significant'.split(
            ' ',
          ),
        rows: [
          ['rank:A', '1000000', '100000', '0.1', '0.099', '0.101', '100000', '', '1', ''],
          [
            'rank:B',
            '1000000',
            '102000',
            '0.102',
            '0.101',
            '0.103',
            '100000',
            '0.02',
            '0.001',
            'true',
          ],
          ['rank:C', '50', '9', '0.18', '0.09', '0.31', '30', '0.8', '0.06', 'false'],
        ],
      },
    });
  });
  await page.goto('/reports/ab-report?file=' + fileName);
  await page.getByText('在桶对比大盘查看').click();
  await expect(page.getByText(/最大正向 lift \+2\.00%/)).toBeVisible();
  await page.getByRole('link', { name: /原报表/ }).click();
  await expect(page).toHaveURL(/reports\/ab-report\?file=ab-report-20260901\.csv/);
  expect(new Set(reads)).toEqual(new Set([fileName]));
});

test('切换开关保留两层草稿，只保存当前层的差异', async ({ page }) => {
  await fixture(page);
  let enabled = true;
  let value = 50;
  const writes: string[] = [];
  await page.route('**/api/console/report/index', (r) => r.fulfill({ json: [] }));
  await page.route('**/api/experiment', (r) =>
    r.fulfill({
      json: {
        enabled,
        staticLayers: { rank: { variants: { A: value, B: 50 } }, recall: { variants: { C: 50 } } },
        overrides: {},
      },
    }),
  );
  await page.route('**/api/experiment/enabled?*', (r) => {
    enabled = false;
    return r.fulfill({ json: { ok: true } });
  });
  await page.route('**/api/experiment/**/weight?*', (r) => {
    const url = new URL(r.request().url());
    writes.push(url.pathname + url.search);
    value = Number(url.searchParams.get('value'));
    return r.fulfill({ json: { ok: true } });
  });
  await page.setViewportSize({ width: 390, height: 844 });
  await page.goto('/experiment');
  const a = page.getByLabel('rank/A 权重');
  const c = page.getByLabel('recall/C 权重');
  await a.fill('42');
  await c.fill('18');
  await page.getByRole('switch', { name: '全局实验开关' }).click();
  await expect(page.getByRole('switch', { name: '全局实验开关' })).not.toBeChecked();
  await expect(a).toHaveValue('42');
  await page
    .getByRole('button', { name: /^保\s*存$/ })
    .first()
    .click();
  await expect(page.getByText(/rank 层上次保存/)).toBeVisible();
  await expect(c).toHaveValue('18');
  expect(writes).toEqual(['/api/experiment/rank/A/weight?value=42']);
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBe(390);
});

test('管理员切换普通账号期间卸载受保护视图，完成后不再发起指标请求', async ({ page }) => {
  await fixture(page);
  let release!: () => void;
  const ready = new Promise<void>((r) => {
    release = r;
  });
  let reads = 0;
  await page.route('**/api/console/system/metrics', (r) => {
    reads++;
    return r.fulfill({ json: { available: true, recommendP99Ms: 10, checkedAt: 1700000000000 } });
  });
  await page.route('**/api/auth/login', async (r) => {
    await ready;
    return r.fulfill({ json: { roles: ['USER'], token: 'isolated-new' } });
  });
  await page.goto('/observability');
  await expect(page.getByRole('heading', { name: '服务端指标' })).toBeVisible();
  await expect.poll(() => reads).toBeGreaterThan(0);
  await page.getByLabel(/^当前身份/).click();
  await page.getByLabel(/^切换为 user/).click();
  await expect(page.getByRole('heading', { name: '服务端指标' })).toBeHidden();
  const oldReads = reads;
  release();
  await expect(page.getByText('没有访问权限')).toBeVisible();
  await expect(page.getByLabel(/^当前身份 user/)).toBeVisible();
  expect(reads).toBe(oldReads);
});

test('切换账户失败不恢复旧身份或草稿', async ({ page }) => {
  await fixture(page);
  await page.route('**/api/auth/login', (r) =>
    r.fulfill({ status: 503, json: { code: 'SERVICE_UNAVAILABLE' } }),
  );
  await page.goto('/recommend');
  await page.getByLabel('调试用户', { exact: true }).fill('22');
  await page.getByLabel(/^当前身份/).click();
  await page.getByLabel(/^切换为 user/).click();
  await expect(page).toHaveURL(/\/login$/);
  await expect(page.getByLabel(/^当前身份/)).toHaveCount(0);
  expect(
    await page.evaluate(() =>
      ['recsys_username', 'recsys_token', 'recsys_roles'].map((k) => localStorage.getItem(k)),
    ),
  ).toEqual([null, null, null]);
});

test('用户画像的晚到标题补齐原表，查询后更新链接与全局对象', async ({ page }) => {
  await fixture(page);
  let release!: () => void;
  const ready = new Promise<void>((r) => {
    release = r;
  });
  await page.route('**/api/console/user/*', (r) =>
    r.fulfill({
      json: {
        userId: Number(r.request().url().split('/').pop()),
        exists: true,
        stats: {
          actionCounts: { CLICK: 1 },
          totalInteractions: 1,
          bucketsSeen: [],
          distinctCategories: 1,
        },
        recentBehavior: [{ itemId: 1, action: 'CLICK', ts: 1782800000000 }],
        realtime: { available: true, rtCategoryPrefs: {}, recentSeqItems: [1] },
      },
    }),
  );
  await page.route('**/api/user/*/interests', (r) =>
    r.fulfill({
      json: { userId: Number(new URL(r.request().url()).pathname.split('/')[3]), categories: [] },
    }),
  );
  await page.route('**/api/console/items?*', async (r) => {
    await ready;
    return r.fulfill({ json: [{ itemId: 1, title: '延迟标题' }] });
  });
  await page.goto('/user360?userId=1');
  const body = page.locator('.ant-table-tbody').first();
  await expect(body).toContainText('#1');
  release();
  await expect(body).toContainText('延迟标题');
  await page.getByLabel('查询用户').fill('3');
  await page.getByRole('button', { name: /查\s*询/ }).click();
  await expect(page).toHaveURL(/user360\?userId=3$/);
  await expect(page.getByText(/当前查询 · 用户 3/)).toBeVisible();
  expect(await page.evaluate(() => localStorage.getItem('recsys.console.userId'))).toBe('3');
});

test('竞价图展开后才挂载，键盘收起再开不会重复下载或重查广告', async ({ page }) => {
  await fixture(page);
  let calls = 0;
  const chunks: string[] = [];
  page.on('request', (r) => {
    if (r.resourceType() === 'script' && r.url().includes('AdBiddingChart')) chunks.push(r.url());
  });
  await page.route('**/api/search-ads?*', (r) => {
    calls++;
    return r.fulfill({
      json: {
        requestId: 'price',
        userId: 1,
        ads: [
          {
            adId: 1,
            advertiserId: 2,
            itemId: 4,
            title: '演示广告',
            position: 1,
            bidType: 'CPC',
            channel: 'KW_EXACT',
            ecpm: 6,
            chargedPrice: 0.7,
            pctrCalibrated: 0.05,
          },
        ],
      },
    });
  });
  await page.goto('/search-ads');
  const toggle = page.getByRole('button', { name: /竞价报价 · 按各广告计费单位/ });
  await expect(toggle).toHaveAttribute('aria-expanded', 'false');
  expect(chunks).toHaveLength(0);
  const chart = page.locator('main canvas');
  await expect(chart).toHaveCount(0);
  await toggle.press('Enter');
  await expect(chart.first()).toBeVisible();
  const downloaded = chunks.length;
  await toggle.press('Space');
  await expect(chart.first()).not.toBeVisible();
  await toggle.press('Enter');
  await expect(chart.first()).toBeVisible();
  expect(chunks).toHaveLength(downloaded);
  expect(calls).toBe(1);
});
