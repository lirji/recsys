import { beforeEach, expect, it, vi } from 'vitest';
import {
  parseExperimentContext,
  parseVersions,
  applyExperimentCommand,
  experimentResource,
} from '../experimentVersions';
import { lastCommand, queryVersionCommand, submitVersionCommand } from '../versionCommands';
import { resolveIdentity } from '../scoped';
import { revokeExposureSession } from '../../exposure/identity';
import { draftPlan, snapshotDiff } from '../../components/experiment/versionDraft';

const fake = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
  token: vi.fn(),
  features: {
    experimentVersions: true,
    experimentCommands: true,
    incidents: true,
    incidentActions: true,
  },
}));
vi.mock('../client', () => ({ http: { get: fake.get, post: fake.post } }));
vi.mock('../../auth/oidc', () => ({ resolveToken: fake.token }));
vi.mock('../../config/features', () => ({ features: fake.features }));
const snapshot = {
  enabled: true,
  staticEnabled: true,
  staticLayers: { rank: { enabled: false, variants: { A: 40, B: 50 } } },
  overrides: {},
};
const data = {
  version: 'v2',
  snapshot,
  versions: [{ version: 'v1', effectiveAt: 44 }],
  allowedActions: ['APPLY', 'CLEAR', 'ROLLBACK'],
};
const segment = { version: 'v1', snapshot, fromMs: 10, toMs: 20 };
const file = 'ab-report-test.csv';
const history = {
  fileName: file,
  runId: 'run-1',
  fromMs: 10,
  toMs: 40,
  segments: [segment, { ...segment, fromMs: 30, toMs: 40 }],
};
const current = parseVersions(data);
const signal = new AbortController().signal;
beforeEach(() => {
  revokeExposureSession();
  vi.resetAllMocks();
  fake.features.experimentCommands = true;
  fake.token.mockResolvedValue(
    'header.' + btoa(JSON.stringify({ sub: 'test-operator' })) + '.fixture',
  );
});

it('历史片段必须对应运行文件、处于窗口且不重叠，保留空档', () => {
  expect(parseExperimentContext(history, file).gaps).toBe(1);
  for (const row of [
    { ...history, fileName: 'another.csv' },
    { ...history, segments: [segment, segment] },
    { ...history, toMs: 32 },
    { ...history, fromMs: 20 },
  ]) {
    expect(() => parseExperimentContext(row, file)).toThrow();
  }
});

it.each([
  { version: '../' },
  { snapshot: { ...snapshot, enabled: 'true' } },
  { versions: [...data.versions, ...data.versions] },
  { allowedActions: ['UNKNOWN'] },
  { snapshot: { ...snapshot, staticLayers: { rank: { enabled: true, variants: { A: -1 } } } } },
])('拒绝未知授权、错配置或重复版本', (patch) => {
  expect(() => parseVersions({ ...data, ...patch })).toThrow();
});

it('保留覆盖来源，识别生效值相同但回退后果不同的版本', () => {
  const checked = parseVersions({
    ...data,
    snapshot: {
      ...snapshot,
      overrides: { enabled: 'true', 'rank.enabled': false, 'rank.A.weight': '40' },
    },
  }).snapshot;
  expect(checked.overrides).toEqual({ enabled: true, 'rank.enabled': false, 'rank.A.weight': 40 });
  const { rows } = snapshotDiff(checked, snapshot);
  expect(rows.map((r) => r.label)).toEqual([
    '覆盖 enabled',
    '覆盖 rank.enabled',
    '覆盖 rank.A.weight',
  ]);
});

it.each([
  { overrides: { 'rank.A.weight': '999' } },
  { overrides: { 'rank.A.weight': '41' } },
  { overrides: { 'rank.A.weight': true } },
  { overrides: { 'rank.enabled': 'true' } },
  { overrides: { 'missing.enabled': true } },
  { enabled: false },
  {
    staticLayers: {
      rank: { enabled: true, variants: { 'A.B': 10 } },
      'rank.A': { enabled: true, variants: { B: 10 } },
    },
  },
])('拒绝冲突、未知或存在歧义的实验覆盖', (patch) => {
  expect(() => parseVersions({ ...data, snapshot: { ...snapshot, ...patch } })).toThrow();
});

it('只生成变化项，保留零和关闭值，重基不能默默丢失已删除变体', () => {
  const { changes, invalid } = draftPlan(
    snapshot,
    new Map<string, number | boolean | null>([
      ['', false],
      ['rank/A', 40],
      ['rank/B', 0],
      ['rank', true],
      ['rank/C', 2],
      ['missing', null],
    ]),
  );
  expect(changes).toEqual({
    enabled: false,
    layers: [{ layer: 'rank', enabled: true, weights: [{ variant: 'B', value: 0 }] }],
  });
  expect(invalid).toEqual(['rank/C 权重', 'missing 开关']);
  const diff = snapshotDiff(snapshot, {
    ...snapshot,
    staticLayers: { rank: { enabled: false, salt: 'abc', variants: { B: 30 } } },
  });
  expect(diff.rows).toHaveLength(2);
  expect(diff.saltChanges).toEqual(['rank']);
});

it('停写、无权、指向自身版本、重复变体均无写入', async () => {
  const id = await resolveIdentity();
  expect(() =>
    applyExperimentCommand(id, { ...current, allowedActions: [] }, { action: 'CLEAR' }),
  ).toThrow();
  expect(() =>
    applyExperimentCommand(id, current, { action: 'ROLLBACK', targetVersion: current.version }),
  ).toThrow();
  const weight = { variant: 'A', value: 42 };
  expect(() =>
    applyExperimentCommand(id, current, {
      action: 'APPLY',
      changes: { layers: [{ layer: 'rank', weights: [weight, weight] }] },
    }),
  ).toThrow();
  fake.features.experimentCommands = false;
  await expect(applyExperimentCommand(id, current, { action: 'CLEAR' })).rejects.toMatchObject({
    code: 'FORBIDDEN',
  });
  expect(fake.post).not.toHaveBeenCalled();
});

it('命令错号、原版本假完成不能解锁，停写仍可核对，查询旧号不复用其他操作结果', async () => {
  const id = await resolveIdentity();
  fake.post.mockResolvedValueOnce({
    data: { commandId: 'mismatch', state: 'COMPLETED', version: 'v3' },
  });
  const receipt = await applyExperimentCommand(id, current, { action: 'CLEAR' });
  expect(receipt.state).toBe('UNCERTAIN');
  await expect(applyExperimentCommand(id, current, { action: 'CLEAR' })).rejects.toMatchObject({
    code: 'CONFLICT',
  });
  fake.features.experimentCommands = false;
  const read = (version: string) =>
    fake.get.mockResolvedValueOnce({
      status: 200,
      data: { commandId: receipt.id, state: 'COMPLETED', version },
    });
  read('v2');
  await expect(queryVersionCommand(id, experimentResource, receipt.id, signal)).rejects.toThrow();
  expect(lastCommand(experimentResource)?.state).toBe('UNCERTAIN');
  read('v3');
  await expect(
    queryVersionCommand(id, experimentResource, receipt.id, signal),
  ).resolves.toMatchObject({ state: 'COMPLETED', version: 'v3' });
  read('v4');
  await expect(queryVersionCommand(id, experimentResource, receipt.id, signal)).rejects.toThrow();
  expect(lastCommand(experimentResource)?.version).toBe('v3');
  expect(fake.post).toHaveBeenCalledTimes(1);
});

it('回执核对事件号，换身份后旧结果不能进入新会话', async () => {
  const id = await resolveIdentity();
  const resource = { kind: 'incident', id: 'i-1' } as const;
  fake.post.mockImplementationOnce(async (_path, body) => ({
    data: { incidentId: 'i-2', commandId: body.commandId, state: 'COMPLETED', version: 'v2' },
  }));
  const result = await submitVersionCommand(id, resource, {
    action: 'CLAIM',
    expectedVersion: 'v1',
  });
  expect(result.state).toBe('UNCERTAIN');
  fake.get.mockImplementationOnce(async () => {
    revokeExposureSession();
    return {
      status: 200,
      data: { incidentId: 'i-1', commandId: result.id, state: 'COMPLETED', version: 'v2' },
    };
  });
  await expect(queryVersionCommand(id, resource, result.id, signal)).rejects.toMatchObject({
    code: 'ERR_CANCELED',
  });
  expect(lastCommand(resource)).toBeUndefined();
  expect(fake.post).toHaveBeenCalledTimes(1);
});
