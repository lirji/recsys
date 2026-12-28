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
