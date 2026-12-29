import { test, expect, screens, items } from './fixture';

test('本人交付、可见、原号恢复、理由、屏蔽与撤销', async ({ page, events }) => {
  await page.goto('/me/feed');
  await expect(page.getByRole('heading', { name: '为我推荐' })).toBeVisible();
  await expect(page.getByText('调试用户')).toHaveCount(0);
  await page.getByRole('button', { name: '获取推荐' }).click();
  const card = page.getByRole('article').first();
  await expect(card.getByText(items[0].title)).toBeVisible();
  await expect.poll(() => events.filter((x) => x.endsWith(' VISIBLE')).length).toBeGreaterThan(0);
  await screens(page, 'me-feed');
  await card.getByRole('button', { name: '推荐理由' }).click();
  await expect(card.getByText('近期热门')).toBeVisible();
  await card.getByRole('button', { name: '查看详情' }).click();
  await expect(card.getByText(items[0].description)).toBeVisible();
  await expect.poll(() => events.filter((x) => x.endsWith(' CLICK')).length).toBe(1);
  await page.reload();
  await expect(card.getByText(items[0].title)).toBeVisible();
  expect(events.filter((x) => x.startsWith('PUT /api/me/deliveries/'))).toHaveLength(1);
  await card.getByRole('button', { name: '调整推荐' }).click();
  await page.getByRole('menuitem', { name: '屏蔽这条内容' }).click();
  await expect(page.getByRole('dialog')).toBeVisible();
  await screens(page, 'me-confirm');
  await page.getByRole('button', { name: '确认屏蔽' }).click();
  await expect(page.getByText(items[0].title, { exact: true })).toHaveCount(0);
  await page.getByRole('link', { name: '管理偏好' }).click();
  await expect(page.getByRole('heading', { name: '我的偏好' })).toBeVisible();
  await expect(page.getByText('内容编号 10')).toBeVisible();
  await screens(page, 'me-preferences');
  await page.getByRole('button', { name: '撤销屏蔽' }).click();
  await page.getByRole('button', { name: '确认撤销' }).click();
  await expect(page.getByText('暂无生效中的偏好')).toBeVisible();
  expect(events.filter((x) => x.startsWith('PUT /api/me/preference-commands/'))).toHaveLength(2);
});
test('会话独立授权与清除，离线等待后按原身份提交', async ({ page, events, context }) => {
  await page.goto('/me/feed');
  await page.getByRole('switch', { name: '会话推荐' }).click();
  await expect(page.getByRole('switch', { name: '会话推荐' })).toBeChecked();
  await page.getByRole('button', { name: '获取推荐' }).click();
  const first = page.getByRole('article').first();
  await expect(first).toBeVisible();
  await context.setOffline(true);
  await page.waitForTimeout(1250);
  expect(events.filter((x) => x.includes(' VISIBLE'))).toEqual([]);
  await context.setOffline(false);
  await expect.poll(() => events.filter((x) => x.endsWith(' VISIBLE')).length).toBeGreaterThan(0);
  await first.getByRole('button', { name: '查看详情' }).click();
  await expect
    .poll(() =>
      events.some((x) => x.startsWith('PUT /api/me/session-events/') && x.endsWith(' CLICK')),
    )
    .toBe(true);
  await expect
    .poll(
      () => events.some((x) => x.startsWith('PUT /api/me/session-events/') && x.endsWith(' DWELL')),
      { timeout: 9500 },
    )
    .toBe(true);
  await page.getByRole('switch', { name: '会话推荐' }).click();
  await expect.poll(() => events.some((x) => x.endsWith(' CLOSE'))).toBe(true);
  await expect(page.getByRole('switch', { name: '会话推荐' })).not.toBeChecked();
});
test('身份撤权与错误响应都清空本人内容', async ({ page, events }) => {
  await page.goto('/me/feed');
  await page.getByRole('button', { name: '获取推荐' }).click();
  await expect(page.getByRole('article').first()).toBeVisible();
  await page.route('**/api/me/deliveries/**', (route) => route.fulfill({ status: 403, json: {} }));
  await page.getByRole('button', { name: '换一批' }).click();
  await expect(page.getByText(/无权访问个人内容/)).toBeVisible();
  await expect(page.getByRole('article')).toHaveCount(0);
  expect(events.filter((x) => x.includes('/receipts/'))).toHaveLength(0);
});
test('后台或失焦期间不计时，连续满足时限后才发可见', async ({ page, events }) => {
  await page.addInitScript(() => {
    document.hasFocus = () => false;
  });
  await page.goto('/me/feed');
  await page.getByRole('button', { name: '获取推荐' }).click();
  await expect(page.getByRole('article').first()).toBeVisible();
  await page.waitForTimeout(1150);
  expect(events.some((x) => x.includes('/receipts/'))).toBe(false);
  await page.evaluate(() => {
    document.hasFocus = () => true;
    window.dispatchEvent(new Event('focus'));
  });
  await page.waitForTimeout(250);
  expect(events.some((x) => x.includes('/receipts/'))).toBe(false);
  await expect.poll(() => events.some((x) => x.endsWith(' VISIBLE'))).toBe(true);
});
test('不允许的建议和全屏蔽都不产生曝光', async ({ page, events }) => {
  await page.route('**/api/me/deliveries/*', (route) =>
    route.fulfill({
      json: {
        operationId: route.request().url().split('/').pop(),
        deliveryId: items[0].exposureId,
        state: 'COMPLETE',
        policyVersion: 'natural-text-v1',
        minRatioBps: 5000,
        minDurationMs: 1000,
        issuedAt: Date.now(),
        expiresAt: Date.now() + 300000,
        measurable: true,
        degraded: false,
        emptyReason: 'NO_ELIGIBLE_ITEMS',
        items: [],
      },
    }),
  );
  await page.goto('/me/feed');
  await page.getByRole('button', { name: '获取推荐' }).click();
  await expect(page.getByText('暂无合适的内容')).toBeVisible();
  expect(events.some((x) => x.includes('/receipts/'))).toBe(false);
});
