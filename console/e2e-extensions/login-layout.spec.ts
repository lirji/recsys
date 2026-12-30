import { test, expect, screens } from './fixture';

test('登录样式随页面加载，切换断点时表单可用', async ({ page }) => {
  await page.goto('/login');
  await expect(page.locator('.lpa-root')).toHaveCSS('display', 'flex');
  await expect(page.locator('.lpa-form-panel')).toBeVisible();
  await screens(page, 'login');
});
