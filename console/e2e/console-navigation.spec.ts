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
test('断点导航与无权返回',async({page})=>{
 await fixture(page)
 await page.goto('/unknown')
 for(const width of [390,767,768,991,992,1440]){
 await page.setViewportSize({width,height:844})
 await expect(page.locator('.shell-sider')).toHaveCount(width>=992?1:0)
 if(width<992)await page.getByLabel('展开菜单').click()
 await expect(page.getByRole('navigation').first()).toBeVisible()
 await expect.poll(()=>page.evaluate(()=>document.documentElement.scrollWidth)).toBeLessThanOrEqual(width)
 if(process.env.SHOTS) await page.screenshot({path:process.env.SHOTS+'/'+width+'.png',animations:'disabled'})
 if(width<992){await page.keyboard.press('Escape');await expect(page.getByRole('dialog')).toBeHidden()}
 }
})
