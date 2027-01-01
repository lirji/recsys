import type { Page } from '@playwright/test';
import { expect, test, screens } from './fixture';
import { traceId } from './evidence';

const root = '**/api/console/incidents';
const path = '/alerts?tab=incidents&source=latency';
const openedAt = 1700000000000;
const item = {
  incidentId: 'inc-1',
  source: 'latency',
  state: 'OPEN',
  severity: 'ERROR',
  version: 'v1',
  openedAt,
  lastSeenAt: openedAt + 60000,
  assigneeLabel: null,
};
const detail = {
  ...item,
  summary: '推荐服务耗时超过当前窗口基线',
  allowedActions: ['CLAIM', 'TRANSFER', 'RESOLVE'],
  assignees: [{ id: 'oncall-1', label: '值班甲' }],
  canReadLogs: true,
  timeline: [{ atMs: openedAt, action: 'OPEN', actorLabel: '监控服务' }],
};
const goto = async (page: Page) => {
  await page.goto(path);
  await page.getByRole('button', { name: '查看事件 inc-1' }).click();
  await expect(page.getByText(detail.summary)).toBeVisible();
  return page.getByRole('dialog');
};
async function list(page: Page) {
  await page.route(root + '?*', (route) =>
    route.fulfill({ json: { items: [item], nextCursor: null } }),
  );
}
test('相同来源分开显示，游标不落地址。日志只按合法范围主动读，空、截断与撤权分开', async ({
  page,
}) => {
  const cursors: (string | null)[] = [];
  const logs: URLSearchParams[] = [];
  await page.route(root + '?*', (route) => {
    const p = new URL(route.request().url()).searchParams;
    expect(p.get('source')).toBe('latency');
    expect(p.get('limit')).toBe('20');
    cursors.push(p.get('cursor'));
    return route.fulfill({
      json: p.has('cursor')
        ? { items: [{ ...item, incidentId: 'inc-3' }], nextCursor: null }
        : { items: [item, { ...item, incidentId: 'inc-2' }], nextCursor: 'opaque-next' },
    });
  });
  await page.route(root + '/inc-1', (route) => route.fulfill({ json: detail }));
  await page.route(root + '/inc-1/logs?*', (route) => {
    const p = new URL(route.request().url()).searchParams;
    logs.push(p);
    if (logs.length > 2)
      return route.fulfill({ status: 403, json: { code: 'FORBIDDEN', message: 'private-error' } });
    return route.fulfill({
      json: {
        incidentId: 'inc-1',
        truncated: logs.length === 2,
        items:
          logs.length === 1
            ? []
            : [
                {
                  atMs: openedAt,
                  service: 'rec-engine',
                  level: 'WARN',
                  traceId,
                  summary: '读取索引超时',
                  attributes: 'private-info',
                },
              ],
      },
    });
  });
  await page.goto(path);
  await expect(page.getByRole('button', { name: /查看事件 inc-/ })).toHaveCount(2);
  await screens(page, 'incidents');
  await page.getByText('下一批').click();
  await expect(page.getByRole('button', { name: '查看事件 inc-3' })).toBeVisible();
  expect(page.url()).not.toContain('opaque-next');
  await page.getByText('上一批').click();
  await page.getByRole('button', { name: '查看事件 inc-1' }).click();
  expect(cursors).toEqual([null, 'opaque-next', null]);
  const drawer = page.getByRole('dialog');
  await expect(drawer.getByText(detail.summary)).toBeVisible();
  const read = drawer.getByRole('button', { name: '读取日志' });
  await drawer.getByLabel('日志 traceId').fill('0'.repeat(32));
  await expect(read).toBeDisabled();
  expect(logs).toHaveLength(0);
  await drawer.getByLabel('日志 traceId').fill('');
  await read.click();
  await expect(drawer.getByText('此范围没有可见日志')).toBeVisible();
  expect(logs[0].has('traceId')).toBe(false);
  expect(Number(logs[0].get('toMs')) - Number(logs[0].get('fromMs'))).toBe(900000);
  await drawer.getByLabel('日志 traceId').fill(traceId.toUpperCase());
  await read.click();
  await expect(drawer).toContainText('读取索引超时');
  await expect(drawer).toContainText('服务端已截断');
  await expect(drawer).not.toContainText('private-info');
  expect(logs[1].get('traceId')).toBe(traceId);
  expect(page.url()).not.toContain(traceId);
  await screens(page, 'incident-logs');
  await read.click();
  await expect(drawer).toContainText('当前无日志读取权限');
  await expect(drawer).not.toContainText('读取索引超时');
  await expect(read).toHaveCount(0);
});

test('移交对象变化时未提交，恢复信号后保留时间线，禁止再次处置', async ({ page }) => {
  await list(page);
  let reads = 0;
  let resolved = false;
  await page.route(root + '/inc-1', (route) => {
    const first = ++reads === 1;
    return route.fulfill({
      json: {
        ...detail,
        canReadLogs: false,
        assignees: first ? detail.assignees : [],
        ...(resolved
          ? {
              state: 'RESOLVED',
              version: 'v2',
              allowedActions: [],
              timeline: [
                ...detail.timeline,
                { atMs: openedAt + 120000, action: 'RESOLVE', actorLabel: '值班乙' },
              ],
            }
          : {}),
      },
    });
  });
  let writes = 0;
  await page.route(root + '/inc-1/actions', (route) => {
    const data = route.request().postDataJSON();
    writes++;
    expect(data).toEqual({
      commandId: expect.any(String),
      expectedVersion: 'v1',
      action: 'RESOLVE',
    });
    resolved = true;
    return route.fulfill({
      json: { commandId: data.commandId, state: 'COMPLETED', version: 'v2', incidentId: 'inc-1' },
    });
  });
  const drawer = await goto(page);
  await expect(drawer.getByText('当前无日志读取权限')).toBeVisible();
  await expect(drawer.getByRole('button', { name: '读取日志' })).toHaveCount(0);
  await drawer.getByRole('combobox', { name: '移交对象' }).press('ArrowDown');
  await page.getByText('值班甲 · oncall-1', { exact: true }).last().click();
  await drawer.getByRole('button', { name: /^移\s*交$/ }).click();
  await expect(drawer).toContainText('移交给 值班甲');
  await expect(drawer.getByRole('button', { name: /取\s*消/ })).toBeFocused();
  await screens(page, 'incident-proposal');
  await drawer.getByRole('button', { name: '确认移交' }).click();
  await expect(drawer).toContainText('本次未提交');
  expect(writes).toBe(0);
  await expect(drawer.getByRole('button', { name: /^移\s*交$/ })).toBeDisabled();
  await drawer.getByRole('button', { name: '标记恢复' }).click();
  await drawer.getByRole('button', { name: '确认标记恢复' }).click();
  await expect(drawer).toContainText('事件已恢复');
  await expect(drawer).toContainText('标记恢复 · 值班乙');
  await expect(drawer.getByText('命令已完成', { exact: false })).toBeVisible();
  await expect(drawer.getByRole('button', { name: '标记恢复' })).toHaveCount(0);
  expect(writes).toBe(1);
});

test('并发认领 409 回读新版本和处理人，不重发；撤权后隐藏详情', async ({ page }) => {
  await list(page);
  let writes = 0,
    denied = false;
  await page.route(root + '/inc-1', (route) =>
    denied
      ? route.fulfill({ status: 403, json: { code: 'FORBIDDEN' } })
      : route.fulfill({
          json: writes
            ? {
                ...detail,
                version: 'v2',
                state: 'ACKNOWLEDGED',
                assigneeLabel: '另一位处理人',
                allowedActions: [],
                canReadLogs: false,
              }
            : detail,
        }),
  );
  await page.route(root + '/inc-1/actions', (route) => {
    writes++;
    return route.fulfill({ status: 409, json: { code: 'CONFLICT' } });
  });
  const drawer = await goto(page);
  await drawer.getByRole('button', { name: /^认\s*领$/ }).click();
  await drawer.getByRole('button', { name: '确认认领' }).click();
  await expect(drawer).toContainText('版本冲突');
  await expect(drawer).toContainText('另一位处理人');
  await expect(drawer).toContainText('版本 v2');
  expect(writes).toBe(1);
  denied = true;
  await drawer.getByText('刷新详情').click();
  await expect(drawer).toContainText('当前无权查看此事件');
  await expect(drawer).not.toContainText('另一位处理人');
  await expect(drawer).not.toContainText(detail.summary);
});

test('响应丢失与未查到原号时继续互斥，重开只查原号，完成后读真实事件', async ({ page }) => {
  await list(page);
  let completed = false;
  let queries = 0;
  const writes: string[] = [];
  await page.route(root + '/inc-1', (route) =>
    route.fulfill({
      json: completed
        ? {
            ...detail,
            version: 'v2',
            state: 'ACKNOWLEDGED',
            assigneeLabel: '我方处理人',
            allowedActions: ['RESOLVE'],
          }
        : detail,
    }),
  );
  await page.route(root + '/inc-1/actions', (route) => {
    const data = route.request().postDataJSON();
    expect(data).toEqual({ commandId: expect.any(String), action: 'CLAIM', expectedVersion: 'v1' });
    writes.push(data.commandId);
    return route.abort('timedout');
  });
  await page.route(root + '/inc-1/actions/*', (route) => {
    expect(route.request().url().split('/').pop()).toBe(writes[0]);
    if (++queries === 1) return route.fulfill({ status: 404, json: {} });
    completed = queries === 3;
    return route.fulfill({
      json: {
        incidentId: 'inc-1',
        commandId: writes[0],
        state: completed ? 'COMPLETED' : 'PENDING',
        version: completed ? 'v2' : 'v1',
      },
    });
  });
  const drawer = await goto(page);
  const claim = drawer.getByRole('button', { name: /^认\s*领$/ });
  await claim.click();
  await drawer.getByRole('button', { name: '确认认领' }).evaluate((el) => {
    (el as HTMLElement).click();
    (el as HTMLElement).click();
  });
  await expect(drawer).toContainText('未收到可核验的回执');
  await expect(claim).toBeDisabled();
  const lookup = drawer.getByText('按原号核对');
  await lookup.click();
  await expect(drawer).toContainText('未查到原命令');
  await expect(claim).toBeDisabled();
  await drawer
    .getByRole('button', { name: /close|关\s*闭/i })
    .first()
    .click();
  await expect(drawer).toHaveCount(0);
  await page.reload();
  await page.getByRole('button', { name: '查看事件 inc-1' }).click();
  await expect(drawer).toContainText(writes[0]);
  await expect(claim).toBeDisabled();
  await lookup.click();
  await expect(drawer).toContainText('命令已接收');
  await expect(claim).toBeDisabled();
  await lookup.click();
  await expect(drawer).toContainText('我方处理人');
  expect(writes).toHaveLength(1);
  expect(queries).toBe(3);
});

test('确认重读期间关抽屉，不让迟到授权触发写入', async ({ page }) => {
  await list(page);
  let release!: () => void;
  const delay = new Promise<void>((resolve) => {
    release = resolve;
  });
  let reads = 0;
  await page.route(root + '/inc-1', async (route) => {
    if (++reads === 2) await delay;
    await route.fulfill({ json: detail });
  });
  const drawer = await goto(page);
  await drawer.getByRole('button', { name: /^认\s*领$/ }).click();
  await drawer.getByRole('button', { name: '确认认领' }).click();
  await expect.poll(() => reads).toBe(2);
  await drawer
    .getByRole('button', { name: /close|关\s*闭/i })
    .first()
    .click();
  await expect(drawer).toHaveCount(0);
  release();
  await page.getByRole('button', { name: '查看事件 inc-1' }).click();
  await expect(drawer).toContainText(detail.summary);
  await expect(drawer.getByRole('button', { name: /^认\s*领$/ })).toBeEnabled();
});
test.describe('无管理权限', () => {
  test.use({ role: 'ADVERTISER' });
  test('深链不发任何事件读取', async ({ page }) => {
    await page.goto(path);
    await expect(page.getByText('没有访问权限')).toBeVisible();
  });
});
