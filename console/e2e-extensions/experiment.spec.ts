import type { Page } from '@playwright/test';
import { expect, test, screens } from './fixture';

const snapshot = (weight = 45) => ({
  staticEnabled: true,
  enabled: true,
  staticLayers: {
    rank: { enabled: true, variants: { A: weight, B: 50 }, salt: 'rank-01' },
    recall: { enabled: false, variants: { base: 75, hot: 25 } },
  },
  overrides: { 'rank.A.weight': String(weight) },
});
const current = (version = 'v2', weight = 45) => ({
  version,
  snapshot: snapshot(weight),
  allowedActions: ['APPLY', 'ROLLBACK', 'CLEAR'],
  versions: [{ version: 'v1', effectiveAt: 1_790_000_000_000 }],
});
const confirm = (p: Page) => p.getByRole('button', { name: '确认提交' });
const edit = (p: Page) => p.getByLabel('rank/A 权重');
const review = (p: Page) => p.getByRole('button', { name: '核对变更' });

test('预检冲突与 409 都保留草稿，恢复后原子提交，响应丢失只按同一编号核对', async ({ page }) => {
  let reads = 0;
  let state = current();
  const submissions: { commandId: string; expectedVersion: string; changes: unknown }[] = [];
  let lookups = 0;
  await page.route('**/api/experiment/versions', (route) => {
    reads++;
    if (reads === 2) state = current('v3', 35);
    return route.fulfill({ json: state });
  });
  await page.route('**/api/experiment/commands', (route) => {
    const data = route.request().postDataJSON();
    expect(route.request().method()).toBe('POST');
    expect(data.action).toBe('APPLY');
    expect(data.changes).toEqual({
      layers: [{ layer: 'rank', weights: [{ variant: 'A', value: 60 }] }],
    });
    submissions.push(data);
    if (submissions.length === 1) {
      state = current('v4', 42);
      return route.fulfill({ status: 409, json: { code: 'CONFLICT' } });
    }
    state = current('v5', 60);
    return route.abort('timedout');
  });
  await page.route('**/api/experiment/commands/*', (r) => {
    const commandId = submissions[1].commandId;
    expect(r.request().method()).toBe('GET');
    expect(r.request().url()).toContain('/commands/' + commandId);
    lookups++;
    return r.fulfill({
      json: {
        commandId,
        state: lookups === 1 ? 'PENDING' : 'COMPLETED',
        version: lookups === 1 ? 'v4' : 'v5',
      },
    });
  });
  await page.goto('/experiment');
  await edit(page).fill('60');
  await expect(page.getByText('45 → 60')).toBeVisible();
  await screens(page, 'version-draft');
  await review(page).click();
  const rebase = page.getByRole('button', { name: '以当前版本重新核对' });
  await expect(rebase).toBeVisible();
  await expect(review(page)).toBeDisabled();
  await expect(page.getByText('35 → 60')).toBeVisible();
  expect(submissions).toHaveLength(0);
  await rebase.click();
  await review(page).click();
  await confirm(page).click();
  await expect(page.getByRole('dialog')).toHaveCount(0);
  await expect(page.getByText('42 → 60')).toBeVisible();
  await expect(rebase).toBeVisible();
  await expect(edit(page)).toHaveValue('60');
  await rebase.click();
  await review(page).click();
  await confirm(page).click();
  await expect(page.getByText(/未收到可核验的回执/)).toBeVisible();
  await expect(edit(page)).toBeDisabled();
  const check = page.getByRole('button', { name: '按原号核对' });
  await check.click();
  await expect(page.getByText(/等待完成/)).toBeVisible();
  await expect(review(page)).toBeDisabled();
  await check.click();
  await expect(page.getByText('当前版本 v5')).toBeVisible();
  await expect(edit(page)).toBeEnabled();
  await expect(page.getByText(/草稿差异/)).toHaveCount(0);
  expect(submissions.map((s) => s.expectedVersion)).toEqual(['v3', 'v4']);
  expect(new Set(submissions.map((s) => s.commandId)).size).toBe(2);
  expect(lookups).toBe(2);
  await page.route('**/api/experiment/commands?*', (route) =>
    route.fulfill({
      json: {
        items: [
          {
            commandId: submissions[1].commandId,
            action: 'APPLY',
            state: 'COMPLETED',
            createdAt: new Date().toISOString(),
          },
        ],
      },
    }),
  );
  await page.reload();
  await page.getByText('查询本人近期命令').click();
  await page.getByText('选择原号').click();
  await expect(page.getByLabel('历史命令号')).toHaveValue(submissions[1].commandId);
  await check.click();
  await expect(page.getByText(/命令已完成/)).toBeVisible();
  expect(lookups).toBe(3);
  expect(submissions).toHaveLength(2);
});

test('命令已完成但仍读到旧配置时只许刷新，不能再次提交原草稿', async ({ page }) => {
  let state = current();
  let writes = 0;
  let reads = 0;
  await page.route('**/api/experiment/versions', (route) => {
    reads++;
    return route.fulfill({ json: state });
  });
  await page.route('**/api/experiment/commands', (route) => {
    const { commandId, expectedVersion } = route.request().postDataJSON();
    expect(expectedVersion).toBe('v2');
    writes++;
    return route.fulfill({ json: { commandId, state: 'COMPLETED', version: 'v3' } });
  });
  await page.goto('/experiment');
  await edit(page).fill('60');
  await review(page).click();
  await confirm(page).click();
  await expect(page.getByText('命令已完成 · 版本 v3')).toBeVisible();
  await expect.poll(() => reads).toBe(3);
  const refresh = page.getByRole('button', { name: '刷新当前版本' });
  await expect(refresh).toBeEnabled();
  await expect(edit(page)).toBeDisabled();
  await expect(review(page)).toBeDisabled();
  await expect(page.getByRole('button', { name: '清除全部覆盖' })).toBeDisabled();
  await expect(page.getByText(/仍是提交前的版本/)).toBeVisible();
  await expect(page.getByText(/草稿差异|原草稿未提交/)).toHaveCount(0);
  await screens(page, 'version-lag');
  state = current('v3', 60);
  await refresh.click();
  await expect(page.getByText('当前版本 v3', { exact: true })).toBeVisible();
  await expect(edit(page)).toBeEnabled();
  await expect(edit(page)).toHaveValue('60');
  await expect(page.getByText(/仍是提交前的版本|原草稿未提交/)).toHaveCount(0);
  expect(writes).toBe(1);
});

test('历史版本比对、取消和回滚，核对后清空覆盖各只提交一条命令', async ({ page }) => {
  let state = current();
  const actions: string[] = [];
  await page.route('**/api/experiment/versions', (r) => r.fulfill({ json: state }));
  await page.route('**/api/experiment/versions/v1', (r) =>
    r.fulfill({ json: { version: 'v1', snapshot: snapshot(15) } }),
  );
  await page.route('**/api/experiment/commands', (r) => {
    const { commandId, ...data } = r.request().postDataJSON();
    actions.push(data.action);
    if (data.action === 'ROLLBACK') {
      expect(data).toEqual({ action: 'ROLLBACK', targetVersion: 'v1', expectedVersion: 'v2' });
      state = current('v3', 15);
    } else {
      expect(data).toEqual({ action: 'CLEAR', expectedVersion: 'v3' });
      state = current('v4', 50);
    }
    return r.fulfill({ json: { commandId, state: 'COMPLETED', version: state.version } });
  });
  await page.goto('/experiment');
  await page.getByRole('combobox', { name: '历史版本' }).click();
  await page.getByText(/^v1 ·/).click();
  await expect(page.getByText('45 → 15')).toHaveCount(2);
  await expect(page.getByText('覆盖 rank.A.weight')).toBeVisible();
  await screens(page, 'version-history');
  const rollback = page.getByRole('button', { name: '回滚到所选版本' });
  await rollback.click();
  await expect(confirm(page)).toBeVisible();
  await confirm(page).focus();
  await page.keyboard.press('Escape');
  await expect(confirm(page)).not.toBeVisible();
  expect(actions).toEqual([]);
  await rollback.click();
  await confirm(page).click();
  await expect(page.getByText('当前版本 v3')).toBeVisible();
  await page.getByRole('button', { name: '清除全部覆盖' }).click();
  const dialog = page.getByRole('dialog');
  await expect(dialog.getByText('rank.A.weight')).toBeVisible();
  await expect(dialog.getByText('将移除的值 15')).toBeVisible();
  await screens(page, 'version-clear');
  await confirm(page).click();
  await expect(page.getByText('当前版本 v4')).toBeVisible();
  expect(actions).toEqual(['ROLLBACK', 'CLEAR']);
});

test('预检遇到相同版本但权重已变化，拒绝提交并保留草稿', async ({ page }) => {
  let reads = 0;
  await page.route('**/api/experiment/versions', (r) =>
    r.fulfill({ json: current('v2', ++reads === 1 ? 45 : 30) }),
  );
  await page.goto('/experiment');
  await edit(page).fill('60');
  await review(page).click();
  await expect(page.getByText(/原草稿未提交/)).toBeVisible();
  await expect(edit(page)).toHaveValue('60');
  await expect(confirm(page)).not.toBeVisible();
});

test('版本读取可用但无提交权，不出现旧写入口', async ({ page }) => {
  await page.route('**/api/experiment/versions', (r) =>
    r.fulfill({ json: { ...current(), allowedActions: [] } }),
  );
  await page.goto('/experiment');
  await expect(edit(page)).toBeDisabled();
  await expect(review(page)).toHaveCount(0);
  await expect(page.getByText('清除 override')).toHaveCount(0);
  await expect(page.getByText('按原号核对')).toBeVisible();
});

const name = 'ab-report-20261229.csv';
async function report(page: Page) {
  await page.route('**/api/console/report/index', (r) =>
    r.fulfill({ json: [{ fileName: name, timestamp: '20261229' }] }),
  );
  await page.route('**/api/console/report/file?*', (r) =>
    r.fulfill({
      json: {
        fileName: name,
        columns: 'bucket impressions clicks ctr users'.split(' '),
        rows: [['rank:A', '10', '1', '0.1', '9']],
      },
    }),
  );
  await page.goto('/reports/ab-report?file=' + name);
  await expect(page.getByText(/比较条件不足/)).toBeVisible();
}
test('生效配置只按原文件主动读取，标注跨版本与空档，不反推当前值', async ({ page }) => {
  let reads = 0;
  await page.route('**/api/console/report/experiment-context?*', (route) => {
    reads++;
    expect(new URL(route.request().url()).searchParams.get('name')).toBe(name);
    const start = 1_790_000_000_000;
    return route.fulfill({
      json: {
        fileName: name,
        runId: 'report-9',
        fromMs: start,
        toMs: start + 60000,
        segments: [
          { version: 'v1', fromMs: start, toMs: start + 20000, snapshot: snapshot(15) },
          { version: 'v2', fromMs: start + 30000, toMs: start + 60000, snapshot: snapshot() },
        ],
      },
    });
  });
  await report(page);
  expect(reads).toBe(0);
  await page.getByText('查看报表生效配置').click();
  await expect(page.getByText(/报表跨多个配置版本/)).toBeVisible();
  await expect(page.getByText(/存在 1 段未覆盖时间/)).toBeVisible();
  await screens(page, 'version-context');
  expect(reads).toBe(1);
});
test.describe('仅有广告报表权限', () => {
  test.use({ role: 'ADVERTISER' });
  test('不显示或查询实验配置', async ({ page }) => {
    await page.goto('/reports/ab-report');
    await expect(page.getByText('没有访问权限')).toBeVisible();
    await expect(page.getByText('查看报表生效配置')).toHaveCount(0);
  });
});
