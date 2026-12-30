import { features } from '../config/features';
import {
  array,
  bool,
  identifier,
  integer,
  finite,
  object,
  oneOf,
  requireData,
  text,
  timestamp,
} from './contract';
import { ClientError } from './errors';
import type { ExposureIdentity } from './exposure';
import { traceCandidate } from './observations';
import { scopedGet } from './scoped';

function spanId(value: unknown) {
  const id = text(value, 16);
  requireData(/^(?!0{16}$)[a-f0-9]{16}$/i.test(id));
  return id.toLowerCase();
}

function readSpan(raw: unknown) {
  const row = object(raw);
  const operation = text(row.operation, 160);
  // 仅允许服务名、方法、路径模板，不接收查询串、SQL 文本或任意属性。
  requireData(
    /^(?:(?:GET|POST|PUT|DELETE|PATCH|HEAD|OPTIONS) )?[A-Za-z0-9_./:{}-]+$/.test(operation),
  );
  const duration = integer(row.durationUs, -Number.MAX_SAFE_INTEGER);
  const offset = integer(row.startOffsetUs, -Number.MAX_SAFE_INTEGER);
  requireData(Number.isSafeInteger(offset + Math.max(duration, 0)));
  return {
    spanId: spanId(row.spanId),
    parentId: row.parentId === null ? null : spanId(row.parentId),
    service: identifier(row.service),
    operation,
    startOffsetUs: offset,
    durationUs: duration < 0 ? null : duration,
    status: oneOf(row.status, ['OK', 'ERROR', 'UNSET']),
  };
}
type Span = ReturnType<typeof readSpan>;
export type TimelineRow = Span & { depth: number; note?: string };

/** 先按父子建立森林；孤儿和环中没有根的分量也可见。不会递归重复访问同一个 ID。 */
export function parseTrace(value: unknown, id: string) {
  const row = object(value);
  requireData(
    traceCandidate(id) &&
      typeof row.traceId === 'string' &&
      row.traceId.toLowerCase() === id.toLowerCase(),
  );
  const durationUs = integer(row.durationUs);
  const rootStartMs = timestamp(row.rootStartMs);
  const warnings = new Set<string>();
  const spans = new Map<string, Span>();
  for (const raw of array(row.spans, 300)) {
    const span = readSpan(raw);
    if (spans.has(span.spanId)) {
      warnings.add('重复的调用段已忽略');
      continue;
    }
    if (span.durationUs === null) warnings.add('存在无效时长');
    if (span.startOffsetUs < 0 || span.startOffsetUs + (span.durationUs ?? 0) > durationUs)
      warnings.add('存在超出总时窗的调用段');
    spans.set(span.spanId, span);
  }
  const children = new Map<string, Span[]>();
  const sorted = [...spans.values()].sort((a, b) => a.startOffsetUs - b.startOffsetUs);
  const roots: Span[] = [];
  const orphans: Span[] = [];
  for (const span of sorted) {
    if (span.parentId === null) {
      roots.push(span);
      continue;
    }
    const parent = spans.get(span.parentId);
    if (!parent) {
      orphans.push(span);
      continue;
    }
    if (
      parent.startOffsetUs > span.startOffsetUs ||
      (parent.durationUs !== null &&
        span.durationUs !== null &&
        parent.startOffsetUs + parent.durationUs < span.startOffsetUs + span.durationUs)
    )
      warnings.add('父子时间越界，可能存在时钟偏差或异步调用');
    const group = children.get(span.parentId) ?? [];
    group.push(span);
    children.set(span.parentId, group);
  }
  const visible: TimelineRow[] = [];
  const seen = new Set<string>();
  function visit(span: Span, depth: number, note?: string) {
    if (seen.has(span.spanId)) return;
    seen.add(span.spanId);
    visible.push({ ...span, depth, note });
    for (const child of children.get(span.spanId) ?? []) visit(child, depth + 1);
  }
  for (const span of roots) visit(span, 0);
  if (roots.length > 1) warnings.add('返回多条根调用');
  if (orphans.length) warnings.add('部分父调用缺失');
  for (const span of orphans) visit(span, 0, '父调用缺失');
  // 无根分量沿父链找到环上节点，避免从叶子开始丢失归属。
  for (const span of sorted) {
    if (seen.has(span.spanId)) continue;
    let loop = span;
    const path = new Set<string>();
    while (!path.has(loop.spanId)) {
      path.add(loop.spanId);
      loop = spans.get(loop.parentId!)!;
    }
    warnings.add('检测到循环引用，已断开显示');
    visit(loop, 0, '循环引用');
  }
  if (bool(row.truncated)) warnings.add('服务端已截断');
  return { rootStartMs, durationUs, spans: visible, warnings: [...warnings] };
}

export async function getTrace(id: string, identity: ExposureIdentity, signal: AbortSignal) {
  if (!features.traces || !traceCandidate(id)) throw new ClientError('BAD_REQUEST');
  return parseTrace(
    await scopedGet('/api/console/traces/' + id.toLowerCase(), identity, signal),
    id,
  );
}

/** 与当前已授权调用树绑定，不能显示其他请求或错位窗口的统计。 */
export async function getEvidence(
  id: string,
  start: number,
  identity: ExposureIdentity,
  signal: AbortSignal,
) {
  if (!features.traceEvidence || !traceCandidate(id)) throw new ClientError('BAD_REQUEST');
  const row = object(
    await scopedGet('/api/console/traces/' + id.toLowerCase() + '/evidence', identity, signal),
  );
  const fromMs = timestamp(row.fromMs);
  const release = object(row.release);
  const atMs = timestamp(release.atMs);
  const qps = finite(row.peakQps);
  requireData(
    row.traceId === id.toLowerCase() &&
      row.rootStartMs === start &&
      row.toMs === start &&
      fromMs === start - 900000 &&
      atMs < fromMs &&
      qps > 0,
  );
  return {
    fromMs,
    atMs,
    qps,
    rate: finite(row.peakErrorRate, 0, 1),
    service: oneOf(row.service, ['recommendation', 'ads']),
    version: identifier(release.version),
  };
}
