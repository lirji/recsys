import { describe, expect, it } from 'vitest';
import { parseTrace } from '../traces';
import { addSample, parseSeries, type Sample } from '../series';

const traceId = 'a'.repeat(32);
const rootStartMs = 1700000000000;
const id = (n: number) => n.toString(16).padStart(16, '0');
const span = (n: number, parent: number | null, startOffsetUs = 0, durationUs = 500) => ({
  spanId: id(n),
  parentId: parent === null ? null : id(parent),
  startOffsetUs,
  durationUs,
  operation: 'GET /api/items/{id}',
  service: 'api-gateway',
  status: 'OK',
  private: 'secret',
});
const trace = {
  traceId,
  rootStartMs,
  durationUs: 1000,
  truncated: false,
  spans: [span(1, null, 0, 1000)],
};
describe('调用树', () => {
  it('按父子与时间排序，并行保留同一标尺，额外标签不流入展示', () => {
    const result = parseTrace(
      { ...trace, spans: [span(3, 1, 100, 800), span(2, 1, 10, 700), ...trace.spans] },
      traceId.toUpperCase(),
    );
    expect(result.spans.map((x) => [x.spanId, x.depth])).toEqual([
      [id(1), 0],
      [id(2), 1],
      [id(3), 1],
    ]);
    expect(result.warnings).toEqual([]);
    expect(result.durationUs).toBe(1000);
    expect(JSON.stringify(result)).not.toContain('secret');
  });
  it('无根分量、叶子早于环、孤儿、负时长和截断都可诊断且不重复记段', () => {
    const result = parseTrace(
      {
        ...trace,
        truncated: true,
        spans: [
          span(1, 2, -100),
          span(2, 3),
          span(3, 2),
          span(4, 99, 20, -1),
          span(4, 2),
          span(5, 5),
          span(6, null, 900),
        ],
      },
      traceId,
    );
    expect(new Set(result.spans.map((x) => x.spanId)).size).toBe(6);
    expect(result.spans).toHaveLength(6);
    expect(result.spans.find((r) => r.spanId === id(4))).toMatchObject({
      durationUs: null,
      note: '父调用缺失',
    });
    expect(result.spans.filter((r) => r.note === '循环引用')).toHaveLength(2);
    for (const note of [
      '父子时间越界',
      '无效时长',
      '重复',
      '父调用缺失',
      '超出总时窗',
      '循环引用',
      '截断',
    ])
      expect(result.warnings.join()).toContain(note);
  });
  it('拒绝错号、超限、非法标识、含参数和不安全的操作原文', () => {
    for (const patch of [
      { traceId: 'b'.repeat(32) },
      { spans: Array(301).fill(span(1, null)) },
      { rootStartMs: Infinity },
      { durationUs: -1 },
      { truncated: 'true' },
      ...[
        { spanId: id(0) },
        { parentId: 42 },
        { operation: 'SELECT * FROM users' },
        { operation: 'GET /?q=secret' },
        { status: '200' },
      ].map((changes) => ({ spans: [{ ...span(1, null), ...changes }] })),
    ])
      expect(() => parseTrace({ ...trace, ...patch }, traceId)).toThrow();
  });
});

const query = {
  service: 'recommendation',
  metric: 'p99',
  fromMs: rootStartMs,
  toMs: rootStartMs + 900000,
} as const;
const point = (bucket: number, value: number | null = 0) => ({
  atMs: query.fromMs + bucket * 60000,
  value,
});
const slo = {
  target: 0.9,
  eligible: 10,
  good: 9,
  fromMs: rootStartMs - 3600000,
  toMs: rootStartMs,
};
const series = {
  ...query,
  stepSec: 60,
  source: 'prometheus',
  unit: 'ms',
  coverage: 0,
  points: [point(2, 1), point(0), point(3, null), point(2, 2), point(0), point(15, 3)],
  releases: [{ atMs: query.toMs, version: 'v1.0' }],
  slo,
};
describe('冻结的指标与目标窗口', () => {
  it('保留零值，漏点、冲突和显式空值留断点', () => {
    const result = parseSeries(series, query);
    expect(result).toMatchObject({ missing: 14, conflicts: 1, coverage: 0 });
    expect(result.points.slice(0, 4)).toEqual([
      point(0),
      point(1, null),
      point(2, null),
      point(3, null),
    ]);
    expect(result.points.at(-1)).toEqual(point(15, 3));
    expect(result.slo).toMatchObject({ consumed: 1, over: false });
  });
  it('缺少目标、零分母与预算超支分别表达', () => {
    const result = (params: Partial<typeof slo>) =>
      parseSeries({ ...series, slo: { ...slo, ...params } }, query).slo;
    expect(parseSeries({ ...series, slo: null }, query).slo).toBeNull();
    expect(result({ target: 1 })?.consumed).toBeNull();
    expect(result({ good: 0, eligible: 0 })?.consumed).toBeNull();
    expect(result({ good: 8 })?.over).toBe(true);
    expect(result({ good: 8 })?.consumed).toBeCloseTo(2);
    expect(result({ good: 10 })?.consumed).toBe(0);
  });
  it('拒绝不同服务、口径、时窗、非法分母和越界点', () => {
    for (const patch of [
      { service: 'ads' },
      { metric: 'p95' },
      { unit: 'seconds' },
      { fromMs: 0 },
      { toMs: 1 },
      { coverage: 1.2 },
      { stepSec: 2 },
      { releases: [{ atMs: 0, version: 'v2' }] },
      { points: Array(361).fill(point(1)) },
      { points: [point(-1)] },
      { points: [point(0.1)] },
      { points: [point(2, -1)] },
      { slo: { ...slo, good: 11 } },
      { slo: { ...slo, target: -1 } },
    ])
      expect(() => parseSeries({ ...series, ...patch }, query)).toThrow();
    const ratio = { ...query, metric: 'errorRate' } as const;
    expect(() =>
      parseSeries({ ...series, ...ratio, unit: 'ratio', points: [point(1, 1.1)] }, ratio),
    ).toThrow();
  });
  it('本地采样按检查时间去重倒序，最多 40 条', () => {
    let rows: Sample[] = [];
    for (let i = 45; i >= 1; i--) rows = addSample(rows, { checkedAt: i });
    expect(addSample(rows, { checkedAt: -5 })).toBe(rows);
    expect(addSample(rows, { checkedAt: 36 })).toEqual(rows);
    expect(rows).toHaveLength(40);
    expect(rows.at(-1)?.checkedAt).toBe(6);
  });
});
