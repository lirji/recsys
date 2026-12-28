import { features } from '../config/features';
import { array, finite, identifier, integer, object, requireData, timestamp } from './contract';
import { ClientError } from './errors';
import type { ExposureIdentity } from './exposure';
import { scopedGet } from './scoped';
import type { SystemMetrics } from './types';

export const services = { recommendation: '推荐服务', ads: '广告服务' } as const;
export const metrics = {
  qps: '吞吐',
  errorRate: '错误率',
  p95: 'P95 时延',
  p99: 'P99 时延',
  saturation: '饱和度',
} as const;
export const windows = { '15m': 900_000, '1h': 3_600_000, '24h': 86_400_000 } as const;
export type MetricQuery = {
  service: keyof typeof services;
  metric: keyof typeof metrics;
  fromMs: number;
  toMs: number;
};
export type Point = { atMs: number; value: number | null };

function slo(raw: unknown) {
  if (raw === null) return null;
  const row = object(raw);
  const target = finite(row.target, 0, 1);
  const eligible = integer(row.eligible);
  const good = integer(row.good, 0, eligible);
  const fromMs = timestamp(row.fromMs);
  const toMs = timestamp(row.toMs);
  requireData(fromMs < toMs);
  const budget = eligible * (1 - target);
  return {
    target,
    eligible,
    good,
    fromMs,
    toMs,
    // 用与目标相同的达标率口径判定边界，避免 1 - 0.9 的尾差导致“刚好达标”误报超支。
    consumed: budget <= 0 ? null : good / eligible === target ? 1 : (eligible - good) / budget,
    over: budget > 0 && good / eligible < target,
  };
}

export function parseSeries(value: unknown, query: MetricQuery) {
  const row = object(value);
  const { fromMs, toMs, metric, service } = query;
  const unit = metric === 'qps' ? 'qps' : metric === 'p99' || metric === 'p95' ? 'ms' : 'ratio';
  requireData(
    row.service === service &&
      row.metric === metric &&
      row.unit === unit &&
      row.fromMs === fromMs &&
      row.toMs === toMs,
  );
  const stepSec = integer(row.stepSec, 1, 86400);
  const step = stepSec * 1000;
  const count = Math.floor((toMs - fromMs) / step) + 1;
  requireData(count > 0 && count <= 361);
  const data = new Map<number, number | null>();
  let conflicts = 0;
  for (const raw of array(row.points, 360)) {
    const point = object(raw);
    const time = timestamp(point.atMs);
    requireData(time >= fromMs && time <= toMs && (time - fromMs) % step === 0);
    const n =
      point.value === null ? null : finite(point.value, 0, unit === 'ratio' ? 1 : undefined);
    if (data.has(time) && data.get(time) !== n) {
      data.set(time, null);
      conflicts++;
    } else data.set(time, n);
  }
  const points: Point[] = Array.from({ length: count }, (_, index) => {
    const atMs = fromMs + index * step;
    return { atMs, value: data.get(atMs) ?? null };
  });
  const releases = array(row.releases, 100)
    .map((raw) => {
      const item = object(raw);
      const atMs = timestamp(item.atMs);
      requireData(atMs >= fromMs && atMs <= toMs);
      return { atMs, version: identifier(item.version) };
    })
    .sort((a, b) => a.atMs - b.atMs);
  return {
    unit,
    stepSec,
    source: identifier(row.source),
    coverage: row.coverage === null ? null : finite(row.coverage, 0, 1),
    conflicts,
    points,
    releases,
    slo: slo(row.slo),
    missing: points.filter((p) => p.value === null).length,
  };
}

export async function getSeries(
  query: MetricQuery,
  identity: ExposureIdentity,
  signal: AbortSignal,
) {
  if (
    !features.series ||
    !Object.prototype.hasOwnProperty.call(services, query.service) ||
    !Object.prototype.hasOwnProperty.call(metrics, query.metric) ||
    !Object.values(windows).some(
      (duration) => duration === timestamp(query.toMs) - timestamp(query.fromMs),
    )
  )
    throw new ClientError('BAD_REQUEST');
  return parseSeries(await scopedGet('/api/console/system/series', identity, signal, query), query);
}

export type Sample = { checkedAt: number; data?: SystemMetrics };
export function addSample(prev: Sample[], next: Sample) {
  if (!Number.isSafeInteger(next.checkedAt) || next.checkedAt <= 0) return prev;
  const rows = new Map(prev.map((entry) => [entry.checkedAt, entry]));
  rows.set(next.checkedAt, next);
  return [...rows.values()].sort((a, b) => b.checkedAt - a.checkedAt).slice(0, 40);
}
