import { beforeEach, expect, it, vi } from 'vitest';
import { parseJobDetail, validateJobIntent } from '../jobs';
import { parseReadiness } from '../readiness';
import {
  isOutstanding,
  lastCommand,
  queryVersionCommand,
  submitVersionCommand,
} from '../versionCommands';
import { resolveIdentity } from '../scoped';
import { revokeExposureSession } from '../../exposure/identity';

const fake = vi.hoisted(() => ({
  get: vi.fn(),
  put: vi.fn(),
  token: vi.fn(),
  features: { jobRuns: true, jobCommands: true },
}));
vi.mock('../client', () => ({ http: { get: fake.get, put: fake.put } }));
vi.mock('../../auth/oidc', () => ({ resolveToken: fake.token }));
vi.mock('../../config/features', () => ({ features: fake.features }));
const at = '2026-12-30T00:00:00Z';
const runId = '25c87538-0608-43e6-a5be-33a18f42b514';
const plan = {
  planId: 'a'.repeat(64),
  datasetId: 'b'.repeat(64),
  pipeline: 'RELEASE_AUDIT',
  window: at,
};
const resource = { kind: 'job' as const, id: plan.planId };
const body = { action: 'RUN', expectedVersion: '0', changes: plan };
const receipt = {
  resourceId: plan.planId,
  action: 'RUN',
  version: '2',
  state: 'SUCCEEDED',
  resultRef: runId,
  updatedAt: at,
};

beforeEach(() => {
  revokeExposureSession();
  vi.resetAllMocks();
  fake.features.jobCommands = true;
  fake.token.mockResolvedValue('header.' + btoa(JSON.stringify({ sub: 'operator' })) + '.fixture');
});

it('缺成员与缺流量保持未知，清单外实例不能判通过', () => {
  const base = {
    host: 'rec-engine',
    strategy: 'onnx',
    asOf: 600000,
    expected: 0,
    ready: 0,
    complete: false,
    members: [],
  };
  expect(parseReadiness(base).window).toBeNull();
  expect(() => parseReadiness({ ...base, coverage: 0 })).toThrow();
  const m = {
    instance: 'e1',
    expected: true,
    loaded: true,
    reason: 'READY',
    version: 'v1',
    target: 'v1',
    observedMs: 500000,
    lastSuccessMs: 500000,
    artifact: 'a'.repeat(64),
    probe: 'b'.repeat(64),
  };
  const healthy = { ...base, expected: 1, ready: 1, coverage: 1, complete: true, members: [m] };
  expect(parseReadiness(healthy).complete).toBe(true);
  for (const members of [
    [m, m],
    [m, { ...m, instance: 'e2', expected: false, reason: 'UNLISTED' }],
    [{ ...m, artifact: null }],
    [{ ...m, observedMs: 600001 }],
    [{ ...m, version: 'v2' }],
  ]) {
    expect(() => parseReadiness({ ...healthy, members })).toThrow();
  }
  const execution = {
    schemaVersion: 1,
    scope: 'x',
    instance: 'e1',
    featureRelease: 'x:1',
    rankSha: m.artifact,
    from: 360,
    observedAt: 600,
    members: 1,
    ready: 1,
    requested: 5,
    adopted: 4,
    fallback: 1,
    lanes: { U2U: { requested: 3, onTime: 2, returned: 120, unique: 25 } },
  };
  expect(parseReadiness({ ...healthy, execution }).window?.lanes[0].unique).toBe(25);
  for (const change of [
    { fallback: 0 },
    { adopted: 6 },
    { from: 240 },
    { ready: 2 },
    { rankSha: '1'.repeat(64) },
    { lanes: { U2U: { requested: 2, onTime: 3, returned: 120, unique: 25 } } },
  ]) {
    expect(() => parseReadiness({ ...healthy, execution: { ...execution, ...change } })).toThrow();
  }
});

it('错误的质量结论、运行号、分母和分区进度不渲染为成功', () => {
  const run = {
    ...plan,
    runId,
    state: 'SUCCEEDED',
    inputDigest: 'a'.repeat(64),
    revision: '1',
    version: '2',
    createdAt: at,
    fence: '1',
    expired: false,
    baseReady: true,
  };
  const metric = {
    strategy: 'ALL',
    source: 'DATASET',
    metric: 'MOVIES',
    target: 'staging',
    policy: 'release-v1',
    observedAt: at,
    validUntil: '2026-12-30T00:15:00Z',
    required: true,
    numerator: '1',
    denominator: '1',
    threshold: '1',
    direction: 'MIN',
    status: 'PASSED',
    currentStatus: 'PASSED',
  };
  const result = { run, steps: [], attempts: [], metrics: [metric], moreAttempts: false };
  expect(parseJobDetail(result, runId).run.baseReady).toBe(true);
  for (const metrics of [
    [],
    [metric, metric],
    [{ ...metric, currentStatus: 'STALE' }],
    [{ ...metric, denominator: '0' }],
    [{ ...metric, status: 'NO_DATA' }],
  ])
    expect(() => parseJobDetail({ ...result, metrics }, runId)).toThrow();
  expect(() => parseJobDetail(result, 'other')).toThrow();
  expect(() =>
    parseJobDetail(
      {
        ...result,
        steps: [{ step: 'DATASET', parts: '1', committed: '2', state: 'SUCCEEDED', updatedAt: at }],
      },
      runId,
    ),
  ).toThrow();
});

it('意图限制到登记计划，失联后只允许查原号，取消独立核对', async () => {
  const identity = await resolveIdentity();
  for (const changes of [
    { ...plan, runId },
    { ...plan, file: 'path' },
    { ...plan, window: '2026-02-30T00:00:00Z' },
  ]) {
    expect(() => validateJobIntent(resource.id, 'RUN', '0', changes)).toThrow();
  }
  fake.put.mockRejectedValueOnce(new Error('lost'));
  const pending = await submitVersionCommand(identity, resource, body);
  expect(isOutstanding(pending)).toBe(true);
  await expect(submitVersionCommand(identity, resource, body)).rejects.toThrow();
  expect(fake.put).toHaveBeenCalledTimes(1);
  const lookup = () =>
    queryVersionCommand(identity, resource, pending.id, new AbortController().signal);
  for (const bad of [
    { commandId: runId },
    { resourceId: 'c'.repeat(64) },
    { action: 'RESUME' },
    { resultRef: null },
  ]) {
    fake.get.mockResolvedValueOnce({
      status: 200,
      data: { ...receipt, commandId: pending.id, ...bad },
    });
    await expect(lookup()).rejects.toThrow();
    expect(lastCommand(resource)?.state).toBe('UNCERTAIN');
  }
  fake.get.mockResolvedValueOnce({ status: 200, data: { ...receipt, commandId: pending.id } });
  expect((await lookup()).resultRef).toBe(runId);
  expect(lastCommand(resource)?.state).toBe('COMPLETED');
  revokeExposureSession();
  expect(lastCommand(resource)).toBeUndefined();
});

it('查询返回与受理状态不匹配时保留编号，开关关闭后仍可只读回查', async () => {
  const identity = await resolveIdentity();
  fake.put.mockImplementationOnce(async (url: string) => ({
    status: 200,
    data: { ...receipt, commandId: url.split('/').pop(), state: 'RUNNING' },
  }));
  const pending = await submitVersionCommand(identity, resource, body);
  expect(pending.state).toBe('UNCERTAIN');
  fake.features.jobCommands = false;
  fake.get.mockResolvedValueOnce({
    status: 202,
    data: { ...receipt, commandId: pending.id, state: 'RUNNING' },
  });
  expect(
    (await queryVersionCommand(identity, resource, pending.id, new AbortController().signal)).state,
  ).toBe('PENDING');
  await expect(submitVersionCommand(identity, resource, body)).rejects.toThrow();
  expect(fake.put).toHaveBeenCalledTimes(1);
});
