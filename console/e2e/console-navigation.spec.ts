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
test('普通用户无管理入口和请求', async ({ page }) => {
  await fixture(page, 'USER');
  let runs = 0;
  await page.route('**/api/recommend?*', (r) => {
    runs++;
    return r.fulfill({
      json: {
        userId: 1,
        scene: 'feed',
        items: [{ itemId: 7, score: 1, reason: '敏感结果', recallFrom: ['HOT'], exposureId: 'x' }],
      },
    });
  });
  await page.goto('/recommend');
  await expect(page.getByText('没有访问权限')).toBeVisible();
  expect(runs).toBe(0);
});
test('非法路径', async ({ page }) => {
  await fixture(page);
  await page.goto('/unknown');
  await expect(page.getByText('页面不存在')).toBeVisible();
});
test('按人保留兴趣草稿', async ({ page }) => {
  await fixture(page);
  await page.route('**/api/user/*/interests', (r) =>
    r.fulfill({
      json: { userId: Number(r.request().url().split('/').at(-2)), categories: ['Action'] },
    }),
  );
  await page.goto('/user-interests');
  const input = page.getByRole('combobox', { name: '兴趣类目' });
  await input.fill('Drama');
  await input.press('Enter');
  await input.press('Escape');
  const uid = page.getByLabel('调试用户', { exact: true });
  for (const id of ['2', '1']) {
    await uid.fill(id);
    await uid.blur();
    await expect(page.getByRole('heading', { name: 'userId=' + id, exact: false })).toBeVisible();
    await expect(
      page.locator('.ant-select-selection-item').filter({ hasText: 'Drama' }),
    ).toHaveCount(id === '1' ? 1 : 0);
  }
});
for (const id of [1, 2])
  test('Feed 精确标识及主体 ' + id, async ({ page }) => {
    await fixture(page);
    await page.route('**/api/feed?*', (r) =>
      r.fulfill({
        json: {
          userId: id,
          entries: [
            {
              ad: true,
              adId: 9007199254740992,
              adIdText: '9007199254740993',
              itemId: 7,
              position: 1,
              score: 1,
              reason: '赞助',
              recallFrom: ['AD'],
            },
          ],
        },
      }),
    );
    await page.goto('/feed');
    await page.getByText('拉取混排 Feed').click();
    await expect(
      page.getByText(id === 1 ? /ad #9007199254740993/ : /CONSOLE_USER_DATA_UNAVAILABLE/).first(),
    ).toBeVisible();
    await expect(page.getByText(/9007199254740992/)).toHaveCount(0);
  });
test('断点导航与无权返回', async ({ page }) => {
  await fixture(page);
  await page.goto('/unknown');
  for (const width of [390, 767, 768, 991, 992, 1440]) {
    await page.setViewportSize({ width, height: 844 });
    await expect(page.locator('.shell-sider')).toHaveCount(width >= 992 ? 1 : 0);
    if (width < 992) await page.getByLabel('展开菜单').click();
    await expect(page.getByRole('navigation').first()).toBeVisible();
    await expect
      .poll(() => page.evaluate(() => document.documentElement.scrollWidth))
      .toBeLessThanOrEqual(width);
    if (process.env.SHOTS)
      await page.screenshot({
        path: process.env.SHOTS + '/' + width + '.png',
        animations: 'disabled',
      });
    if (width < 992) {
      await page.keyboard.press('Escape');
      await expect(page.getByRole('dialog')).toBeHidden();
    }
  }
});

test('对象撤权后历史和结果失效', async ({ page }) => {
  await fixture(page);
  let runs = 0;
  await page.route('**/api/recommend?*', (r) =>
    ++runs === 1
      ? r.fulfill({
          json: {
            userId: 1,
            scene: 'feed',
            items: [{ itemId: 8, score: 1, reason: '撤权前结果', recallFrom: ['HOT'] }],
          },
        })
      : r.fulfill({ status: 403, json: { code: 'FORBIDDEN' } }),
  );
  await page.goto('/recommend');
  await expect(page.getByText('历史 (1)')).toBeVisible();
  await page.getByText('获取推荐').click();
  await expect(page.getByText('没有访问权限')).toBeVisible();
  await expect(page.getByText('撤权前结果')).toHaveCount(0);
  expect(runs).toBe(2);
});

for (const account of ['operator', 'other'])
  test('401 后校验登录主体和筛选 ' + account, async ({ page }) => {
    await fixture(page);
    await page.route(
      '**/api/console/user/7',
      (r) => r.fulfill({ status: 401, json: { code: 'UNAUTHORIZED' } }),
      { times: 1 },
    );
    await page.route('**/api/auth/login', (r) =>
      r.fulfill({ json: { token: 'renewed', roles: ['ADMIN'] } }),
    );
    await page.goto('/user360?userId=7&token=private');
    await expect(page.getByLabel('用户名', { exact: true })).toBeVisible();
    expect(await page.evaluate(() => JSON.stringify(history.state))).not.toContain('private');
    await page.getByLabel('用户名', { exact: true }).fill(account);
    await page.getByLabel('密码', { exact: true }).press('Enter');
    await expect(page).toHaveURL(account === 'operator' ? /user360[?]userId=7$/ : /overview$/);
  });
test('路由别名不能绕过角色校验', async ({ page }) => {
  await fixture(page, 'USER');
  let reads = 0;
  await page.route('**/api/recommend?*', (r) => {
    reads++;
    return r.abort();
  });
  for (const path of ['/RECOMMEND', '/%72ecommend']) {
    await page.goto(path);
    await expect(page.getByText('页面不存在')).toBeVisible();
  }
  expect(reads).toBe(0);
});
