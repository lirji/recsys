import { expect, screens, test } from '../e2e-extensions/fixture';

test('无效回调清除参数，重登后登录字段可通过名称识别', async ({ page }) => {
  await page.goto('/callback?code=fixture-code&state=missing-state#test');
  await expect(page.getByRole('heading', { name: '登录失败' })).toBeVisible();
  await expect(page).toHaveURL(/\/callback$/);
  await expect(page.locator('body')).not.toContainText('fixture-code');
  await screens(page, 'callback-error');
  await page.getByRole('button', { name: '重新登录' }).press('Enter');
  await expect(page.getByLabel('用户名', { exact: true })).toBeVisible();
  await expect(page.getByLabel('密码', { exact: true })).toHaveAttribute('type', 'password');
  await expect(page.getByLabel('用户名', { exact: true })).toBeEnabled();
  expect(await page.locator('.lpa-card').evaluate((el) => el.getAnimations().length)).toBe(0);
  await page.setViewportSize({ width: 768, height: 900 });
  const logo = page.locator('.lpa-brand-logo');
  await expect(logo).toBeVisible();
  expect(
    await logo.evaluate((el) => {
      const text = document.createRange();
      text.selectNodeContents(el);
      const height = text.getBoundingClientRect().height;
      return height / parseFloat(getComputedStyle(el).fontSize);
    }),
  ).toBeLessThan(1.75);
});

test('登录模块首次下载失败时可用键盘重新加载', async ({ page }) => {
  await page.route('**/assets/LoginPage-*.js', (route) => route.abort(), { times: 1 });
  await page.goto('/login');
  await expect(page.getByText('登录页面暂时无法加载')).toBeVisible();
  await expect(page.getByLabel('密码', { exact: true })).toHaveCount(0);
  await screens(page, 'login-error');
  await page.getByRole('button', { name: '重新加载' }).press('Enter');
  await expect(page.getByLabel('用户名', { exact: true })).toBeVisible();
  await expect(page.getByLabel('密码', { exact: true })).toHaveAttribute('type', 'password');
});

test('业务页脚本下载失败时等用户主动重载，保留原查询且不重复调用业务接口', async ({ page }) => {
  let downloads = 0;
  let refreshes = 0;
  let reads = 0;
  await page.route('**/assets/AdvertiserList-*.js', (route) => {
    if (route.request().resourceType() === 'fetch') {
      refreshes++;
      expect(route.request().headers()['referer']).toBeUndefined();
      expect(route.request().headers()['authorization']).toBeUndefined();
      return route.continue();
    }
    return ++downloads === 1 ? route.abort() : route.continue();
  });
  await page.route('**/api/advertiser', (route) => {
    expect(route.request().method()).toBe('GET');
    reads++;
    return route.fulfill({ json: [] });
  });
  await page.route('**/api/advertiser/permissions', (route) =>
    route.fulfill({ json: { createAdvertiser: false } }),
  );
  await page.goto('/advertiser?q=春风');
  const warning = page.getByRole('alert').filter({ hasText: '页面暂时无法加载' });
  await expect(warning).toContainText('命令编号');
  await expect(warning).not.toContainText('/assets/');
  await screens(page, 'route-error');
  expect({ downloads, refreshes, reads }).toEqual({ downloads: 1, refreshes: 0, reads: 0 });
  await warning.getByRole('button', { name: '重新加载页面' }).press('Enter');
  await expect(page.getByLabel('查找记录')).toHaveValue('春风');
  await expect.poll(() => reads).toBe(1);
  expect(refreshes).toBeLessThanOrEqual(1);
  expect(downloads).toBe(2);
});
