import { test, expect, screens } from './fixture';

const digest = 'a'.repeat(64);
const row = {
  resource: 'rank',
  version: 'v1',
  strategy: 'dfm',
  target: 'host',
  state: 'APPROVED',
  revision: 2,
  digest,
};
const fields = [
  'item_pop_norm',
  'item_avg_rating',
  'user_act_norm',
  'user_avg_rating',
  'user_cat_affinity',
].map((code) => ({
  code,
  entity: 'user',
  type: 'FLOAT',
  fallback: 0,
  tolerance: 0.001,
  refreshMs: 1000,
  windowMs: 900000,
  ttlMs: 5000,
  source: 'stats',
  calculation: 'v2',
  sensitivity: 'public',
  dependencies: [],
}));
const manifest = {
  owner: 'ops',
  consumers: ['rank'],
  members: ['a', 'b'],
  schema: { fields },
  artifacts: { model: digest },
  featureId: 'vectors',
  featureVersion: 'v5',
  featureDigest: digest,
};
const probes = manifest.members.map((member) => ({
  member,
  loaded: digest,
  inference: true,
  latency: true,
  capacity: true,
  traffic: false,
}));
const evidence = {
  digest,
  revision: 2,
  action: 'SHADOW',
  approvalRef: 'ticket',
  previous: '',
  samples: 80,
  mismatches: 0,
  compatible: true,
  guardrails: true,
  probes,
};
const detail = {
  row,
  manifest,
  evidence,
  policyRef: digest,
  fresh: true,
  allowedActions: ['SHADOW'],
};
test('受权目录、特征依赖、阶段确认及丢失响应回查', async ({ page }) => {
  await page.route('**/api/console/models*', (r) =>
    r.fulfill({ json: { rows: [row], cursor: null } }),
  );
  let completed = false;
  await page.route('**/api/console/models/rank/versions/v1', (r) =>
    r.fulfill({
      json: completed
        ? { ...detail, row: { ...row, state: 'SHADOW', revision: 3 }, allowedActions: [] }
        : detail,
    }),
  );
  let n = 0;
  let result: unknown;
  await page.route('**/api/console/model-commands/*', (r) => {
    if (r.request().method() === 'PUT') {
      const command = r.request().postDataJSON();
      expect(command).toEqual({
        resourceId: 'rank',
        targetVersion: 'v1',
        action: 'SHADOW',
        expectedVersion: 2,
        scopeRef: 'dfm/host',
        approvalRef: 'ticket',
        policyRef: digest,
      });
      result = {
        commandId: r.request().url().split('/').pop(),
        command,
        state: 'SHADOW',
        revision: 3,
      };
      n++;
      completed = true;
      return r.abort();
    }
    return r.fulfill({ json: result });
  });
  await page.goto('/models');
  await page.getByRole('link', { name: 'rank / v1' }).click();
  await expect(page.getByRole('link', { name: '依赖特征 vectors / v5' })).toHaveAttribute(
    'href',
    '/features/vectors/versions/v5',
  );
  await expect(page.getByText('成员齐全', { exact: false })).toBeVisible();
  await screens(page, 'models');
  await page.getByRole('button', { name: /核对阶段/ }).click();
  await page.getByRole('button', { name: '确认记录' }).click();
  await expect(page.getByText(/回执已核对/)).toBeVisible();
  await expect(page.getByRole('button', { name: /核对阶段/ })).toHaveCount(0);
  expect(n).toBe(1);
});
test('缺少成员时不允许核对阶段', async ({ page }) => {
  await page.route('**/api/console/features/rank/versions/v1', (r) =>
    r.fulfill({ json: { ...detail, evidence: { ...evidence, probes: probes.slice(1) } } }),
  );
  await page.goto('/features/rank/versions/v1');
  await expect(page.getByText('缺少探针')).toBeVisible();
  await expect(page.getByRole('button', { name: /核对阶段/ })).toHaveCount(0);
  await page.getByText(/1 · item_pop_norm/).click();
  await expect(page.getByText(/窗口 900000/).first()).toBeVisible();
  await screens(page, 'features');
});
test.describe('非管理员', () => {
  test.use({ role: 'USER' });
  test('深链无权且不取目录', async ({ page }) => {
    await page.goto('/models');
    await expect(page.getByText('没有访问权限')).toBeVisible();
  });
});
