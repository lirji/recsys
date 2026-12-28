import type { Page } from '@playwright/test';

export const traceId = 'ab'.repeat(16);

export async function liveSystem(page: Page) {
  const now = Date.now() - 60000;
  let reads = 0;
  await page.route('**/api/console/system/health', (route) =>
    route.fulfill({
      json: [
        { kind: 'app', service: 'engine', status: 'UP', name: '推荐引擎', checkedAt: now },
        { kind: 'app', service: 'ad', status: 'DOWN', name: '广告服务', checkedAt: now },
      ],
    }),
  );
  await page.route('**/api/console/system/metrics', (route) => {
    reads++;
    if (reads === 3) return route.fulfill({ status: 503, json: { code: 'SERVICE_UNAVAILABLE' } });
    return route.fulfill({
      json: {
        available: true,
        checkedAt: reads <= 2 ? now : Date.now() + 5000,
        recommendP99Ms: reads <= 2 ? 0 : 23,
        recommendAvgMs: 0,
        recommendQps: 6,
        adP99Ms: null,
      },
    });
  });
  return () => reads;
}
