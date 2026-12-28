import { expect, test as base, type Page } from '@playwright/test';
import { join } from 'node:path';

export const test = base.extend<{ role: 'ADMIN' | 'ADVERTISER' | 'USER' }>({
  role: ['ADMIN', { option: true }],
  page: async ({ page, role, baseURL }, runTest) => {
    const unexpected: string[] = [];
    const errors: Error[] = [];
    page.on('pageerror', (error) => errors.push(error));
    await page.addInitScript((role) => {
      if (location.pathname === '/login' || location.pathname === '/callback') return;
      const claims = btoa(
        JSON.stringify({ sub: 'isolated-operator', iss: 'fixture', roles: [role] }),
      );
      localStorage.setItem('recsys_token', 'fixture.' + claims + '.test');
      localStorage.setItem('recsys_username', 'fixture');
      localStorage.setItem('recsys_roles', JSON.stringify([role]));
    }, role);
    await page.route('**/*', (route) => {
      const url = new URL(route.request().url());
      if (url.origin !== baseURL || url.pathname.startsWith('/api/')) {
        unexpected.push(route.request().method() + ' ' + url.pathname);
        return route.abort();
      }
      return route.continue();
    });
    await runTest(page);
    expect(unexpected).toEqual([]);
    expect(errors).toEqual([]);
  },
});
export { expect };

export async function screens(page: Page, name: string) {
  const out = process.env.CONSOLE_SHOTS;
  const previous = page.viewportSize();
  const fits = () =>
    page.evaluate(
      () =>
        document.documentElement.scrollWidth <= window.innerWidth &&
        [...document.querySelectorAll('.ant-drawer-body')].every(
          (node) => node.scrollWidth <= node.clientWidth + 1,
        ),
    );
  await expect.poll(fits).toBe(true);
  // CI 即使不保存图片也要在断点两侧验证文档与抽屉，避免局部回归只有手工验收才能发现。
  if (!previous) return;
  for (const width of [390, 767, 768, 991, 992, 1440]) {
    await page.setViewportSize({ width, height: 900 });
    await page.evaluate(
      () =>
        new Promise<void>((resolve) =>
          requestAnimationFrame(() => requestAnimationFrame(() => resolve())),
        ),
    );
    await expect.poll(fits).toBe(true);
    if (out)
      await page.screenshot({
        path: join(out, name + '-' + width + '.png'),
        animations: 'disabled',
        fullPage: true,
      });
  }
  await page.setViewportSize(previous);
}
