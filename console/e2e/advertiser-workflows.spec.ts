import { expect, test, type Page } from '@playwright/test';

// 所有请求在浏览器边界隔离；写操作只修改本测试闭包，不触达共享广告账户。
const id = '1306381397547552769';
const allowed = { createAdvertiser: true, reviewAds: true, editAds: true, manageAdvertiser: true };
const denied = {
  createAdvertiser: false,
  reviewAds: false,
  editAds: false,
  manageAdvertiser: false,
};
const ad = () => ({
  adId: Number(id),
  adIdText: id,
  advertiserId: 1,
  advertiserIdText: '1',
  itemId: 10,
  title: '审核中的广告',
  landingUrl: '/landing',
  qualityScore: 1,
  status: 'active',
  optimizationType: 'CPC',
  targetCpa: null,
  audienceId: null,
  hasEmbedding: false,
  creatives: [],
  bidwords: [],
  reviewStatus: 'pending_review',
  reviewReason: '机审通过，等待复核',
});
async function fixture(page: Page) {
  await page.addInitScript(() => {
    localStorage.setItem('recsys_token', 'isolated-advertiser-fixture');
    localStorage.setItem('recsys_username', 'fixture-operator');
    localStorage.setItem('recsys_roles', '["ADVERTISER"]');
  });
  await page.route('**/api/**', async (route) => {
    const path = new URL(route.request().url()).pathname;
    if (route.request().method() !== 'GET') return route.abort();
    if (path.endsWith('/permissions')) return route.fulfill({ json: allowed });
    if (path === `/api/advertiser/ad/${id}`) return route.fulfill({ json: ad() });
    if (path.endsWith('/creative') || path.endsWith('/bidword')) return route.fulfill({ json: [] });
    return route.abort();
  });
}

test('默认不开放广告旧写，即使权限接口返回可编辑', async ({ page }) => {
  await fixture(page);
  await page.goto('/advertiser/ad/' + id);
  await expect(page.getByText('待审核', { exact: true })).toBeVisible();
  await expect(page.getByRole('button', { name: /^编\s*辑$/ })).toBeDisabled();
  await expect(page.getByRole('button', { name: '审核通过' })).toBeDisabled();
});

test('旧响应缺少审核状态时显示未知，权限失败可恢复', async ({ page }) => {
  await fixture(page);
  let healthy = false;
  await page.route('**/permissions', (route) =>
    healthy
      ? route.fulfill({ json: denied })
      : route.fulfill({ status: 503, json: { code: 'SERVICE_UNAVAILABLE' } }),
  );
  await page.route(`**/api/advertiser/ad/${id}`, (route) =>
    route.fulfill({ json: { ...ad(), reviewStatus: null, reviewReason: null } }),
  );
  await page.goto(`/advertiser/ad/${id}`);
  await expect(page.getByText('审核状态未知', { exact: true })).toBeVisible();
  await expect(page.getByRole('button', { name: '审核通过' })).toBeDisabled();
  healthy = true;
  await page.getByRole('button', { name: '重试权限查询' }).click();
  await expect(page.getByText('操作权限暂时无法确认')).toHaveCount(0);
  await expect(page.getByRole('button', { name: /^编\s*辑$/ })).toBeDisabled();
});

test('重复标题的列表返回保留过滤条件、页码和行焦点', async ({ page }) => {
  await fixture(page);
  const rows = Array.from({ length: 10 }, (_, i) => ({
    ...ad(),
    adId: i + 1,
    adIdText: String(i + 1),
  }));
  await page.route('**/api/advertiser/1/ad', (r) => r.fulfill({ json: [...rows, ad()] }));
  await page.goto('/advertiser/1/ads?review=pending_review');
  await page.getByLabel('查找记录').fill('审核中');
  await page.locator('.ant-pagination-item-2').click();
  await page.getByRole('link', { name: '审核中的广告' }).click();
  await page.getByRole('button', { name: '返回广告列表' }).click();
  await expect(page.getByLabel('查找记录')).toHaveValue('审核中');
  await expect(page.locator(`[data-row-key="${id}"] a`).first()).toBeFocused();
  expect(new URL(page.url()).searchParams.get('page')).toBe('2');
  await page.getByLabel('查找记录').fill(id);
  await expect(page.getByText(/匹配 1 条/)).toBeVisible();
  expect(new URL(page.url()).searchParams.has('page')).toBe(false);
});
for (const width of [390, 1440]) {
  test(`${width} 宽从广告主到广告再连续返回，两次恢复精确原行`, async ({ page }) => {
    await fixture(page);
    await page.setViewportSize({ width, height: 844 });
    const group = Array.from({ length: 11 }, (_, i) => ({
      advertiserId: i === 10 ? 1 : i + 2,
      name: '同名账户',
      status: 'active',
      dailyBudget: 100,
      spentToday: 0,
      remainingBudget: 100,
    }));
    await page.route('**/api/advertiser', (r) => r.fulfill({ json: group }));
    const items = Array.from({ length: 10 }, (_, i) => ({
      ...ad(),
      adId: i + 2,
      adIdText: String(i + 2),
    }));
    await page.route('**/api/advertiser/1/ad', (r) => r.fulfill({ json: [...items, ad()] }));
    await page.goto('/advertiser?q=同名账户&page=2');
    const entry = page.getByRole('link', { name: '广告', exact: true });
    await entry.press('Enter');
    await page.getByLabel('查找记录').fill('审核中');
    await page.locator('.ant-pagination-item-2').click();
    const target = page.getByRole('link', { name: '审核中的广告' });
    await target.press('Enter');
    await page.getByRole('button', { name: '返回广告列表' }).click();
    await expect(page.locator(`[data-row-key="${id}"] a`).first()).toBeFocused();
    expect(new URL(page.url()).searchParams.get('page')).toBe('2');
    await page.getByRole('button', { name: '返回广告主列表' }).click();
    await expect(entry).toBeFocused();
    await expect(page.getByLabel('查找记录')).toHaveValue('同名账户');
    expect(new URL(page.url()).searchParams.get('page')).toBe('2');
    await expect
      .poll(() =>
        entry.evaluate((el) => {
          const rect = el.getBoundingClientRect();
          return el.contains(
            document.elementFromPoint(rect.x + rect.width / 2, rect.y + rect.height / 2),
          );
        }),
      )
      .toBe(true);
    if (width === 390) {
      await expect(page.locator('.catalog-mobile')).toHaveCount(1);
      expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBe(390);
    }
  });
}

test('投放报表有独立返回路径，无效凭据给出恢复入口', async ({ page }) => {
  await fixture(page);
  await page.setViewportSize({ width: 390, height: 844 });
  let reads = 0;
  await page.route('**/api/advertiser/1/report', (r) => {
    reads++;
    return r.fulfill({
      json: [
        {
          adIdText: id,
          title: '历史广告',
          impressions: 80,
          clicks: 5,
          conversions: 1,
          spend: 2,
          ctr: 0.0625,
          cvr: 0.2,
          ecpm: 25,
        },
      ],
    });
  });
  await page.goto('/advertiser/1/report');
  await expect(page.getByText('无法确认报表身份，未读取账户数据')).toBeVisible();
  expect(reads).toBe(0);
  await page.evaluate(() =>
    localStorage.setItem(
      'recsys_token',
      'test.' + btoa(JSON.stringify({ sub: 'operator', iss: 'fixture' })) + '.local',
    ),
  );
  await page.getByRole('button', { name: '重试身份确认' }).click();
  const link = page.getByRole('link', { name: /历史广告/ });
  await link.click();
  await page.getByRole('button', { name: '返回投放报表' }).click();
  await expect(link).toBeFocused();
  await expect(page.locator('.catalog-mobile')).toContainText(id);
  expect(reads).toBe(2);
});
test('跨页脚本加载期间不能误改上一个列表的同名筛选条件', async ({ page }) => {
  await fixture(page);
  await page.setViewportSize({ width: 390, height: 844 });
  await page.route('**/api/advertiser', (route) =>
    route.fulfill({
      json: [
        {
          advertiserId: 1,
          name: '示例账户',
          status: 'active',
          dailyBudget: 1,
          spentToday: 0,
          remainingBudget: 1,
        },
      ],
    }),
  );
  await page.route('**/api/advertiser/1/ad', (route) => route.fulfill({ json: [ad()] }));
  let release!: () => void;
  const hold = new Promise<void>((done) => {
    release = done;
  });
  await page.route('**/assets/AdList-*.js', async (route) => {
    await hold;
    return route.continue();
  });
  await page.goto('/advertiser?q=示例');
  const entry = page.getByRole('link', { name: '广告', exact: true });
  // 按键派发完后立即记录，不能等断言轮询时旧页才消失。慢脚本和快速输入是两个独立窗口。
  await entry.evaluate((link) => {
    const oldInput = document.querySelector<HTMLInputElement>('[aria-label="查找记录"]')!;
    window.addEventListener(
      'click',
      () => {
        // 在本次事件提交结束、下一次用户输入之前检查。不同引擎在冒泡时的提交位置不同。
        queueMicrotask(() => {
          document.body.dataset.previousFilter =
            link.isConnected && oldInput.isConnected && !oldInput.disabled ? 'active' : 'gone';
        });
      },
      { once: true },
    );
  });
  const loading = page.waitForRequest('**/assets/AdList-*.js');
  try {
    await entry.press('Enter');
    await loading;
    expect(await page.locator('body').getAttribute('data-previous-filter')).toBe('gone');
    await expect(page.getByRole('status', { name: '正在加载页面' })).toBeVisible();
    await expect(page.getByLabel('查找记录')).not.toBeVisible();
    await expect(page.getByRole('button', { name: '新建广告主' })).not.toBeVisible();
  } finally {
    release();
  }
  await expect(page.getByRole('link', { name: '审核中的广告' })).toBeVisible();
  await page.getByLabel('查找记录').fill('审核中');
  await page.getByRole('button', { name: '返回广告主列表' }).click();
  await expect(entry).toBeFocused();
  await expect(page.getByLabel('查找记录')).toHaveValue('示例');
});

test('撤下审核入口后旧书签不查询队列且不恢复旧写', async ({ page }) => {
  await fixture(page);
  const calls: string[] = [];
  page.on('request', (req) => {
    if (
      req.url().includes('/api/advertiser/') &&
      (req.method() !== 'GET' || req.url().includes('/review-queue'))
    )
      calls.push(req.method());
  });
  await page.goto('/ad-reviews?owner=1');
  await expect(page.getByText(/页面不存在|功能未开放/).first()).toBeVisible();
  await page.goto('/advertiser/ad/' + id);
  await expect(page.getByRole('button', { name: '审核通过' })).toBeDisabled();
  await page.goBack();
  await expect(page.getByText(/页面不存在|功能未开放/).first()).toBeVisible();
  expect(calls).toEqual([]);
});
