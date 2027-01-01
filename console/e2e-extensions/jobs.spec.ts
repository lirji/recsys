import type { Page } from '@playwright/test';
import { test, expect, screens } from './fixture';
import { liveSystem } from './evidence';

const id = '27f1a4db-d944-4c55-9230-33df146d1214';
const cursor = '4e705f29-1225-4092-92f2-2b1bf617a9a7';
const now = '2026-12-30T00:10:00Z';
const plan = {
  planId: 'a1f79e22'.repeat(8),
  pipeline: 'RELEASE_AUDIT',
  datasetId: '912bc33a'.repeat(8),
  window: '2026-12-30T00:00:00Z',
  inputDigest: '3eca19f5'.repeat(8),
  revision: '2',
  version: '0',
  createdAt: now,
};
const run = {
  ...plan,
  runId: id,
  state: 'FAILED',
  version: '3',
  fence: '2',
  failureCode: 'JOB_EXECUTION_FAILED',
  expired: false,
};
const quality = {
  target: 'staging',
  policy: 'release-v1',
  source: 'RUNTIME',
  metric: 'ON_TIME',
  strategy: 'U2U',
  required: true,
  status: 'PASSED',
  currentStatus: 'STALE',
  numerator: '20',
  denominator: '20',
  direction: 'MIN',
  threshold: '0.99',
  observedAt: now,
  validUntil: '2026-12-30T00:25:00Z',
  alarm: true,
  transition: 'OPEN',
};
const detail = {
  run,
  steps: [
    {
      step: 'DATASET',
      parts: '1',
      committed: '1',
      updatedAt: now,
      state: 'SUCCEEDED',
      checkpointRef: 'b'.repeat(64),
    },
    {
      step: 'VECTORS',
      parts: '40',
      committed: '16',
      updatedAt: now,
      state: 'FAILED',
      checkpointRef: 'f'.repeat(64),
    },
  ],
  attempts: [
    {
      fence: '2',
      startedAt: now,
      finishedAt: now,
      state: 'FAILED',
      triggerRef: 'command/' + cursor,
      traceId: 'd'.repeat(32),
      failureCode: 'JOB_EXECUTION_FAILED',
    },
  ],
  moreAttempts: false,
  metrics: [],
};
const pageOf = (items: unknown[], nextCursor: string | null = null) => ({
  items,
  nextCursor,
  coverage: 'CREATED_BY_CUTOFF_CURRENT_STATE',
  asOf: now,
});
const access = (page: Page) =>
  page.route('**/api/console/job-access', (route) =>
    route.fulfill({ json: ['VALIDATE', 'RUN', 'RESUME', 'CANCEL'] }),
  );

test('运行记录按原筛选和游标返回，失败分区可核对，撤权后隐藏', async ({ page }) => {
  await liveSystem(page);
  await access(page);
  let denied = false;
  await page.route('**/api/console/jobs?*', (route) => {
    const params = new URL(route.request().url()).searchParams;
    if (denied) return route.fulfill({ status: 403, json: { code: 'FORBIDDEN' } });
    return route.fulfill({
      json:
        params.get('cursor') === cursor && params.get('state') === 'FAILED'
          ? pageOf([run])
          : pageOf(
              [
                { ...run, runId: cursor },
                ...(!params.has('state')
                  ? [
                      {
                        ...run,
                        runId: id,
                        state: 'SUCCEEDED',
                        failureCode: null,
                        baseReady: false,
                        blocked: 'U2U,HOT',
                      },
                    ]
                  : []),
              ],
              cursor,
            ),
    });
  });
  await page.route('**/api/console/jobs/' + id, (route) => route.fulfill({ json: detail }));
  await page.goto('/ops');
  await expect(page.getByText('基础受阻')).toBeVisible();
  await screens(page, 'jobs-list');
  await page.getByRole('combobox', { name: '运行状态' }).click({ force: true });
  await page.locator('.ant-select-item-option-content').getByText('失败', { exact: true }).click();
  await expect(page.locator('.job-record')).toHaveCount(1);
  await page.getByRole('button', { name: '下一批' }).click();
  await expect(page.getByText(id, { exact: true })).toBeVisible();
  await page.getByRole('link', { name: '查看运行' }).click();
  await expect(page.getByText(/已提交 16/)).toBeVisible();
  await screens(page, 'jobs-detail');
  await page.getByRole('button', { name: '从检查点续办' }).click();
  await expect(page.getByRole('dialog')).toContainText('版本 3');
  await page.getByRole('button', { name: '返回核对' }).click();
  await page.getByRole('button', { name: '返回作业列表' }).click();
  await expect(page.getByRole('link', { name: '查看运行' })).toBeFocused();
  await expect(page.getByText('第 2 批')).toBeVisible();
  denied = true;
  await page.getByRole('button', { name: '刷新运行记录' }).click();
  await expect(page.getByText(id, { exact: true })).toHaveCount(0);
});

test('质量读时到期独立于成功的运行，空样本不可作成功', async ({ page }) => {
  await liveSystem(page);
  await access(page);
  await page.route('**/api/console/jobs/' + id, (route) =>
    route.fulfill({
      json: {
        ...detail,
        run: {
          ...run,
          state: 'SUCCEEDED',
          failureCode: null,
          baseReady: true,
          blocked: 'U2U,GRAPH',
        },
        steps: [detail.steps[0]],
        attempts: [{ ...detail.attempts[0], state: 'SUCCEEDED', failureCode: null }],
        metrics: [
          {
            ...quality,
            source: 'DATASET',
            strategy: 'ALL',
            metric: 'MOVIES',
            transition: null,
            currentStatus: 'PASSED',
            alarm: false,
          },
          quality,
          {
            ...quality,
            strategy: 'GRAPH',
            status: 'NO_DATA',
            currentStatus: 'NO_DATA',
            numerator: '0',
            denominator: '0',
          },
        ],
      },
    }),
  );
  await page.goto('/ops/runs/' + id);
  await expect(page.getByText('原判达标')).toBeVisible();
  await expect(page.getByText('基础达标')).toBeVisible();
  await screens(page, 'jobs-quality');
  await page.getByRole('combobox', { name: '质量状态' }).click({ force: true });
  await page
    .locator('.ant-select-item-option-content')
    .getByText('缺样本', { exact: true })
    .click();
  await expect(page.getByRole('table', { name: '质量明细' }).locator('tbody tr')).toHaveCount(1);
  await expect(page.getByText('0 / 0')).toBeVisible();
});

test('预检必须先收到原号成功回执，运行失联不重发，历史仅查本人', async ({ page }) => {
  await liveSystem(page);
  await access(page);
  let validated = false,
    commandId = '';
  const sent: string[] = [];
  await page.route('**/api/console/jobs?*', (route) => route.fulfill({ json: pageOf([]) }));
  await page.route('**/api/console/job-plans?*', (route) =>
    route.fulfill({ json: pageOf([{ ...plan, validated }]) }),
  );
  const receipt = (action: string, state: string) => ({
    commandId,
    state,
    action,
    resourceId: plan.planId,
    version: '2',
    updatedAt: now,
  });
  await page.route('**/api/console/job-commands/*', (route) => {
    const req = route.request();
    const key = req.url().split('/').pop()!;
    if (req.method() === 'GET') {
      expect(key).toBe(commandId);
      validated = true;
      return route.fulfill({ json: receipt('VALIDATE', 'SUCCEEDED') });
    }
    expect(req.method()).toBe('PUT');
    const action = validated ? 'RUN' : 'VALIDATE';
    expect(req.postDataJSON()).toEqual({
      action,
      pipeline: plan.pipeline,
      planId: plan.planId,
      datasetId: plan.datasetId,
      window: plan.window,
      expectedVersion: '0',
    });
    commandId = key;
    sent.push(key);
    if (validated) return route.abort();
    return route.fulfill({ status: 202, json: receipt(action, 'ACCEPTED') });
  });
  await page.route('**/api/console/job-commands?*', (route) =>
    route.fulfill({ json: pageOf([{ ...receipt('RUN', 'SUCCEEDED'), resultRef: id }]) }),
  );
  await page.goto('/ops');
  await page.getByRole('tab', { name: '已登记计划' }).click();
  await page.getByRole('button', { name: /预\s*检/ }).click();
  await expect(page.getByRole('dialog')).toContainText(plan.planId);
  await screens(page, 'jobs-confirm');
  await page.getByRole('button', { name: '确认提交' }).click();
  await expect(page.getByText(/命令已接收/)).toBeVisible();
  await expect(page.getByRole('button', { name: '开始运行' })).toHaveCount(0);
  await page.getByRole('button', { name: '按原号核对' }).click();
  await page.getByRole('button', { name: '开始运行' }).click();
  await page.getByRole('button', { name: '确认提交' }).click();
  await expect(page.getByText(/未收到可核验/)).toBeVisible();
  await expect(page.getByRole('button', { name: '开始运行' })).toBeDisabled();
  await page.reload();
  await page.getByRole('tab', { name: '已登记计划' }).click();
  await expect(page.getByText(commandId, { exact: true })).toBeVisible();
  await expect(page.getByRole('button', { name: '开始运行' })).toBeDisabled();
  await page.getByRole('tab', { name: '我的回执' }).click();
  await expect(page.getByText(commandId, { exact: true })).toBeVisible();
  await expect(page.getByRole('link', { name: '查看运行' })).toHaveAttribute(
    'href',
    '/ops/runs/' + id,
  );
  expect(sent).toHaveLength(2);
  expect(new Set(sent).size).toBe(2);
});

test('部署就绪、清单外实例和实际采用分开显示', async ({ page }) => {
  await liveSystem(page);
  const asOf = Date.parse(now);
  const member = {
    instance: 'engine-1',
    expected: true,
    loaded: true,
    version: 'v12',
    target: 'v12',
    probe: plan.planId,
    artifact: plan.inputDigest,
    observedMs: asOf - 100,
    lastSuccessMs: asOf - 100,
    reason: 'READY',
  };
  await page.route('**/api/console/diagnosis', (route) =>
    route.fulfill({ json: { overall: 'PASS', checkedAt: asOf, checks: [] } }),
  );
  await page.route('**/api/console/readiness', (route) =>
    route.fulfill({
      json: {
        host: 'rec-engine',
        strategy: 'onnx',
        asOf,
        expected: 2,
        ready: 1,
        coverage: 0.5,
        complete: false,
        members: [
          member,
          { ...member, instance: 'engine-2', version: 'v11', reason: 'VERSION_MISMATCH' },
          { ...member, instance: 'engine-3', reason: 'UNLISTED', expected: false },
        ],
        execution: {
          schemaVersion: 1,
          scope: 'isolated',
          featureRelease: 'demo:v2',
          instance: 'engine-1',
          rankSha: member.artifact,
          from: asOf / 1000 - 240,
          observedAt: asOf / 1000,
          members: 3,
          ready: 1,
          requested: 23,
          adopted: 20,
          fallback: 3,
          lanes: { U2U: { requested: 23, onTime: 20, returned: 1000, unique: 572 } },
        },
      },
    }),
  );
  await page.goto('/diagnosis');
  await expect(page.getByText('版本不符')).toBeVisible();
  await expect(page.getByText('尚未全部就绪')).toBeVisible();
  await expect(page.getByText('572')).toBeVisible();
  await screens(page, 'readiness');
});

test('巡检文件导出前撤权，清除已显示的数据且不生成下载', async ({ page }) => {
  let reads = 0,
    downloads = 0;
  page.on('download', () => downloads++);
  await page.route('**/api/console/jobs/' + id, (r) =>
    ++reads === 1
      ? r.fulfill({
          json: {
            ...detail,
            run: { ...run, state: 'SUCCEEDED', failureCode: null },
            metrics: [quality],
          },
        })
      : r.fulfill({ status: 403, json: {} }),
  );
  await page.goto('/reports/release-audit?run=' + id);
  await expect(page.getByText('STALE', { exact: true })).toBeVisible();
  await page.getByRole('button', { name: '导出 CSV' }).click();
  await expect(page.getByText('重新读取')).toBeVisible();
  await expect(page.getByText('STALE', { exact: true })).toHaveCount(0);
  expect(reads).toBe(2);
  expect(downloads).toBe(0);
});
