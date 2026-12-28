import { expect, test, type Page } from '@playwright/test';

// 所有请求在浏览器边界隔离；写操作只修改本测试闭包，不触达共享广告账户。
const id = '1306381397547552769';
const creativeId = '1306381397513998336';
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

test('广告编辑保留精确ID，清除定向失败可恢复；桌面和窄屏无溢出', async ({ page }, testInfo) => {
  await fixture(page);
  let writes = 0;
  let current = ad();
  await page.route(`**/api/advertiser/ad/${id}`, async (route) => {
    if (route.request().method() === 'PUT') {
      writes++;
      const body = route.request().postDataJSON();
      expect(body.audienceId).toBe('0');
      expect(body.title).toBe('输入必须保留');
      if (writes === 1)
        return route.fulfill({ status: 503, json: { code: 'SERVICE_UNAVAILABLE' } });
      current = { ...current, ...body, audienceId: null };
    }
    return route.fulfill({ json: current });
  });
  await page.goto(`/advertiser/ad/${id}`);
  await expect(page.getByText('待审核', { exact: true })).toBeVisible();
  await expect(page.getByText('投放中', { exact: true })).toHaveCount(0);
  await page.getByRole('button', { name: /^编\s*辑$/ }).click();
  const dialog = page.getByRole('dialog', { name: '编辑广告' });
  await dialog.getByLabel('标题', { exact: true }).fill('输入必须保留');
  await dialog.getByRole('button', { name: /确\s*定|OK/ }).click();
  await expect(page.getByText('[SERVICE_UNAVAILABLE]', { exact: false })).toBeVisible();
  await expect(dialog).toBeVisible();
  await expect(dialog.getByLabel('标题', { exact: true })).toHaveValue('输入必须保留');
  await dialog.getByRole('button', { name: /确\s*定|OK/ }).click();
  await expect(dialog).not.toBeVisible();
  await expect(page.getByText('输入必须保留', { exact: true }).first()).toBeVisible();
  expect(writes).toBe(2);
  await page.screenshot({ path: testInfo.outputPath('advertiser-desktop.png'), fullPage: true });
  await page.getByRole('button', { name: '收起菜单' }).click();
  await page.setViewportSize({ width: 390, height: 844 });
  await expect
    .poll(() => page.evaluate(() => document.documentElement.scrollWidth))
    .toBeLessThanOrEqual(390);
  await page.screenshot({ path: testInfo.outputPath('advertiser-mobile.png'), fullPage: true });
});

test('驳回失败保留原因，权限撤销后关闭所有写入口', async ({ page }) => {
  await fixture(page);
  let revoked = false;
  await page.route('**/permissions', (route) =>
    route.fulfill({ json: revoked ? denied : allowed }),
  );
  await page.route(`**/api/advertiser/ad/${id}/review?*`, async (route) => {
    expect(new URL(route.request().url()).searchParams.get('reason')).toBe('需要修改落地页');
    revoked = true;
    return route.fulfill({ status: 403, json: { code: 'FORBIDDEN' } });
  });
  await page.goto(`/advertiser/ad/${id}`);
  await page.getByRole('button', { name: /^驳\s*回$/ }).click();
  const dialog = page.getByRole('dialog', { name: '驳回广告' });
  await dialog.getByLabel('驳回原因').fill('需要修改落地页');
  await dialog.getByRole('button', { name: /确\s*定|OK/ }).click();
  await expect(dialog).toBeVisible();
  await expect(dialog.getByLabel('驳回原因')).toHaveValue('需要修改落地页');
  await expect(dialog.getByRole('button', { name: /确\s*定|OK/ })).toBeDisabled();
  await dialog.getByRole('button', { name: /取\s*消|Cancel/ }).click();
  await expect(page.getByRole('button', { name: /^编\s*辑$/ })).toBeDisabled();
  await expect(page.getByRole('button', { name: '审核通过' })).toBeDisabled();
  await expect(page.getByRole('button', { name: '新增创意' })).toBeDisabled();
});

test('创意加载失败可重试，编辑使用未经取整的原始ID', async ({ page }) => {
  await fixture(page);
  let healthy = false;
  const creative = {
    creativeId: Number(creativeId),
    creativeIdText: creativeId,
    adId: Number(id),
    adIdText: id,
    title: '精确创意',
    landingUrl: '/creative',
    status: 'active',
  };
  await page.route(`**/api/advertiser/ad/${id}/creative`, (route) =>
    healthy
      ? route.fulfill({ json: [creative] })
      : route.fulfill({ status: 503, json: { code: 'SERVICE_UNAVAILABLE' } }),
  );
  let updated = false;
  await page.route(`**/api/advertiser/creative/${creativeId}`, async (route) => {
    expect(route.request().method()).toBe('PUT');
    expect(route.request().postDataJSON().title).toBe('更新后的精确创意');
    expect(route.request().postDataJSON().status).toBe('active');
    creative.title = '更新后的精确创意';
    updated = true;
    return route.fulfill({ json: creative });
  });
  await page.goto(`/advertiser/ad/${id}`);
  const card = page
    .locator('.ant-card')
    .filter({ has: page.getByRole('button', { name: 'picture 创意', exact: true }) });
  await expect(card.getByRole('alert')).toContainText('[SERVICE_UNAVAILABLE]');
  await expect(card.getByRole('table')).toHaveCount(0);
  healthy = true;
  await card.getByRole('button', { name: /^重\s*试$/ }).click();
  await expect(card.getByRole('row').filter({ hasText: '精确创意' })).toContainText(creativeId);
  await card.getByRole('button', { name: /^编\s*辑$/ }).click();
  const dialog = page.getByRole('dialog', { name: '编辑创意' });
  await dialog.getByLabel('标题', { exact: true }).fill('更新后的精确创意');
  await dialog.getByRole('button', { name: /确\s*定|OK/ }).click();
  await expect(dialog).not.toBeVisible();
  expect(updated).toBe(true);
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

test('未知创意状态阻止提交，新增只发送启停状态', async ({ page }) => {
  await fixture(page);
  const writes: string[] = [];
  const legacy = { creativeId: 22, adIdText: id, title: '历史创意', status: 'approved' };
  await page.route(`**/api/advertiser/ad/${id}/creative`, (r) => {
    if (r.request().method() === 'GET') return r.fulfill({ json: [legacy] });
    writes.push(r.request().postDataJSON().status);
    return r.fulfill({ json: { ...legacy, status: 'active' } });
  });
  await page.route('**/api/advertiser/creative/22', (r) => {
    writes.push('unexpected');
    return r.abort();
  });
  await page.goto(`/advertiser/ad/${id}`);
  await page
    .getByRole('row')
    .filter({ hasText: '历史创意' })
    .getByRole('button', { name: /编\s*辑/ })
    .click();
  const dialog = page.getByRole('dialog');
  await dialog.getByRole('button', { name: /确\s*定|OK/ }).click();
  await expect(dialog.getByText('请选择启用或暂停')).toBeVisible();
  await dialog.getByRole('button', { name: /取\s*消|Cancel/ }).click();
  expect(writes).toEqual([]);
  await page.getByRole('button', { name: '新增创意' }).click();
  await dialog.getByLabel('标题', { exact: true }).fill('新的创意');
  await dialog.getByRole('button', { name: /确\s*定|OK/ }).click();
  await expect(dialog).toBeHidden();
  expect(writes).toEqual(['active']);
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
