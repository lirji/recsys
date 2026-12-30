import { describe, it, expect, beforeEach, vi } from 'vitest';
import { parseAlerts, alertChanges } from '../alerts';
import {
  getIncidentLogs,
  getIncidents,
  incidentSearch,
  parseDetail,
  parseLogs,
  parseIncidentPage,
  sameIntent,
} from '../incidents';
import { resolveIdentity } from '../scoped';
import { submitVersionCommand } from '../versionCommands';
import { revokeExposureSession } from '../../exposure/identity';

const fake = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
  token: vi.fn(),
  features: { incidents: true, incidentActions: true },
}));
vi.mock('../client', () => ({ http: { get: fake.get, post: fake.post } }));
vi.mock('../../auth/oidc', () => ({ resolveToken: fake.token }));
vi.mock('../../config/features', () => ({ features: fake.features, isolatedRecall: false, isolatedRank: false }));

const row = {
  incidentId: 'i-123',
  version: 'v1',
  source: 'latency',
  state: 'OPEN',
  severity: 'ERROR',
  openedAt: 100,
  lastSeenAt: 200,
  assigneeLabel: null,
} as const;
const raw = {
  ...row,
  summary: '链路延迟',
  allowedActions: ['CLAIM', 'TRANSFER'],
  assignees: [{ label: '值班甲', id: 'a' }],
  canReadLogs: true,
  timeline: [{ action: 'OPEN', actorLabel: '系统', atMs: 100 }],
};
const detail = parseDetail(raw, row);
const actor = { kind: 'incident', id: 'i-123' } as const;
const range = { fromMs: 110, toMs: 200 };
const traceId = 'a'.repeat(32);
const item = {
  summary: '受限摘要',
  level: 'WARN',
  service: 'engine',
  atMs: 140,
  traceId,
  private: 'secret',
};
const logs = { incidentId: row.incidentId, truncated: true, items: [item] };
const signal = new AbortController().signal;
beforeEach(() => {
  revokeExposureSession();
  vi.resetAllMocks();
  fake.features.incidents = true;
  fake.features.incidentActions = true;
  fake.token.mockResolvedValue('header.' + btoa(JSON.stringify({ sub: 'test' })) + '.fixture');
});

it('无法冻结版本动作时不发送命令', async () => {
  const identity = await resolveIdentity();
  vi.stubGlobal('structuredClone', undefined);
  try {
    await expect(
      submitVersionCommand(identity, actor, { expectedVersion: 'v1', action: 'CLAIM' }),
    ).rejects.toMatchObject({ code: 'SERVICE_UNAVAILABLE' });
    expect(fake.post).not.toHaveBeenCalled();
  } finally {
    vi.unstubAllGlobals();
  }
});

describe('信号和事件契约', () => {
  it('只按来源和级别比较数量，时间和文案不同不代表恢复', () => {
    const event = { source: 'latency', level: 'ERROR', message: '示例', ts: 1 };
    const before = parseAlerts([event, event, { ...event, source: 'service' }]);
    const next = parseAlerts([event, { ...event, ts: 2, message: '新文案' }]);
    expect(alertChanges(before, next)).toEqual([
      { source: 'service', level: 'ERROR', before: 1, after: 0 },
    ]);
    for (const other of [
      'login',
      null,
      [{}],
      [{ ...event, ts: '1' }],
      [{ ...event, source: 'constructor' }],
    ])
      expect(() => parseAlerts(other)).toThrow();
  });
  it('不把无效来源、状态、时窗悄悄放宽成全量查询', () => {
    for (const s of [
      'source=invalid',
      'state=',
      'state=OPEN&state=RESOLVED',
      'fromMs=1',
      'toMs=20',
      'fromMs=1&toMs=999999999',
      'fromMs=2&toMs=1',
      'fromMs=0x1&toMs=2',
    ])
      expect(incidentSearch(new URLSearchParams(s)).invalid).toBe(true);
    expect(
      incidentSearch(new URLSearchParams('source=service&fromMs=1&toMs=100&atMs=99')),
    ).toMatchObject({
      invalid: false,
      atMs: 99,
      filter: { source: 'service', fromMs: 1, toMs: 100 },
    });
  });
  it('列表允许多条同源事件，拒绝错范围、时间不相交、重复号及超长游标', () => {
    const data = { items: [row, { ...row, incidentId: 'i-124' }], nextCursor: 'next-token' };
    expect(parseIncidentPage(data, range).items).toHaveLength(2);
    for (const patch of [
      { items: [row, row] },
      { items: [{ ...row, lastSeenAt: 109 }] },
      { items: [{ ...row, source: 'service' }] },
      { items: [{ ...row, incidentId: '../url' }] },
      { nextCursor: 'a'.repeat(513) },
    ])
      expect(() =>
        parseIncidentPage({ ...data, ...patch }, { ...range, source: 'latency' }),
      ).toThrow();
  });
  it('详情绑定原事件和创建时刻，已恢复不允许继续处置', () => {
    for (const patch of [
      { incidentId: 'other' },
      { openedAt: 99 },
      { source: 'service' },
      { state: 'RESOLVED' },
      { allowedActions: ['WRITE'] },
      { assignees: [...raw.assignees, ...raw.assignees] },
      { canReadLogs: 1 },
    ])
      expect(() => parseDetail({ ...raw, ...patch }, row)).toThrow();
    expect(parseDetail({ ...raw, state: 'RESOLVED', allowedActions: [] }, row).state).toBe(
      'RESOLVED',
    );
  });
  it('交接确认时版本、处理人、动作或目标变更均使原意图作废', () => {
    expect(sameIntent(detail, detail, 'CLAIM')).toBe(true);
    expect(sameIntent(detail, detail, 'TRANSFER', 'a')).toBe(true);
    expect(sameIntent(detail, detail, 'TRANSFER')).toBe(false);
    for (const patch of [
      { version: 'v2' },
      { assigneeLabel: '其他人' },
      { allowedActions: [] },
      { assignees: [] },
      { assignees: [{ id: 'a', label: '他人' }] },
    ])
      expect(sameIntent(detail, { ...detail, ...patch }, 'TRANSFER', 'a')).toBe(false);
  });
  it('日志按事件、追踪和时间范围逐项检查且只读白名单字段', () => {
    const result = parseLogs(logs, row.incidentId, range, traceId.toUpperCase());
    expect(result.truncated).toBe(true);
    expect(JSON.stringify(result)).not.toContain('secret');
    for (const patch of [
      { incidentId: 'other' },
      { items: Array(101).fill(item) },
      { items: [{ ...item, atMs: 109 }] },
      { items: [{ ...item, traceId: null }] },
      { items: [{ ...item, traceId: 'b'.repeat(32) }] },
    ])
      expect(() => parseLogs({ ...logs, ...patch }, row.incidentId, range, traceId)).toThrow();
  });
});

it('关闭、无权、非法参数不向日志或事件动作发请求', async () => {
  const identity = await resolveIdentity();
  await expect(
    getIncidentLogs(identity, { ...detail, canReadLogs: false }, range, traceId, signal),
  ).rejects.toThrow();
  await expect(getIncidentLogs(identity, detail, range, '0'.repeat(32), signal)).rejects.toThrow();
  await expect(
    getIncidentLogs(identity, detail, { fromMs: 0, toMs: 86400001 }, undefined, signal),
  ).rejects.toThrow();
  for (const invalid of [
    { action: 'CLAIM', assigneeId: 'x' },
    { action: 'TRANSFER' },
    { action: 'DELETE' },
    { action: 'RESOLVE', changes: {} },
  ])
    await expect(
      submitVersionCommand(identity, actor, { expectedVersion: 'v1', ...invalid }),
    ).rejects.toThrow();
  fake.features.incidents = false;
  fake.features.incidentActions = false;
  await expect(getIncidents(identity, {}, undefined, signal)).rejects.toThrow();
  await expect(getIncidentLogs(identity, detail, range, undefined, signal)).rejects.toThrow();
  await expect(
    submitVersionCommand(identity, actor, { expectedVersion: 'v1', action: 'CLAIM' }),
  ).rejects.toThrow();
  expect(fake.post).not.toHaveBeenCalled();
  expect(fake.get).not.toHaveBeenCalled();
});
