import { expect, test } from '@playwright/test';

test.skip(process.env.VITE_DEBUG_DECISIONS_ENABLED !== 'true', '需要隔离对比构建');

for (const width of [1280, 390]) {
  test('同批次诊断与失败隔离 ' + width, async ({ page }, info) => {
    await page.setViewportSize({ width, height: 900 });
    await page.addInitScript(() => {
      localStorage.setItem('recsys_token', 'isolated-diagnostic');
      localStorage.setItem('recsys_username', 'diagnostic');
      localStorage.setItem('recsys_roles', '["ADMIN"]');
    });
    const writes: string[] = [];
    let requests = 0;
    await page.route('**/api/**', async (route) => {
      const req = route.request();
      const path = new URL(req.url()).pathname;
      if (path !== '/api/debug/decisions') {
        if (req.method() !== 'GET' || path.startsWith('/api/recommend')) writes.push(path);
        return route.fulfill({ json: [] });
      }
      expect(req.method()).toBe('POST');
      expect(req.postDataJSON()).toEqual([2, 1]);
      requests++;
      if (requests === 3)
        return route.fulfill({ status: 503, json: { code: 'SERVICE_UNAVAILABLE' } });
      const ok = requests === 1;
      await route.fulfill({
        json: {
          batch: '18c5fc89-22ef-4bc3-b32f-6b9800704c68',
          requested: 'onnx',
          served: ok ? 'onnx' : 'none',
          reason: ok ? 'ok' : 'model_unavailable',
          artifact: ok ? 'a'.repeat(64) : null,
          comparable: ok,
          ruleMicros: 48,
          modelMicros: 152,
          rows: [2, 1].map((itemId, i) => ({
            itemId,
            rulePosition: i + 1,
            ruleScore: 0.6 - i / 10,
            modelPosition: ok ? 2 - i : null,
            modelScore: ok ? 0.3 + i / 10 : null,
            gained: ok ? 2 * i - 1 : null,
          })),
        },
      });
    });
    await page.goto('/strategy-lab');
    const input = page.getByLabel('候选物品编号');
    const run = page.getByRole('button', { name: '运行对比' });
    await input.fill('2,2');
    await expect(run).toBeDisabled();
    await input.fill('2,1');
    await run.click();
    await expect(page.getByText('规则与 ONNX 排序', { exact: true })).toBeVisible();
    await expect(page.getByText('+1', { exact: true })).toBeVisible();
    expect(
      await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth),
    ).toBeTruthy();
    await expect(page.getByLabel('调试用户')).toHaveCount(0);
    await page.evaluate(() =>
      Promise.all(
        document
          .getAnimations()
          .filter((a) => a.effect?.getTiming().iterations !== Infinity)
          .map((a) => a.finished.catch(() => {})),
      ),
    );
    await page.screenshot({ path: info.outputPath('comparison.png'), fullPage: true });
    await run.click();
    await expect(page.getByText('本次不可比较')).toBeVisible();
    await expect(page.getByText('名次变化')).toHaveCount(0);
    await run.click();
    await expect(page.getByText('对比失败', { exact: true })).toBeVisible();
    expect(requests).toBe(3);
    expect(writes).toEqual([]);
  });
}
