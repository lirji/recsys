import type { parseTrace } from '../../api/traces';

export type Trace = ReturnType<typeof parseTrace>;

// 只使用已授权、核验过的段号和时间。并行区间按并集合并，不能相加推断关键路径。
export function inspectTrace(trace: Trace) {
  const { spans, durationUs, warnings, rootStartMs } = trace;
  const root = spans.filter((s) => s.parentId === null);
  if (
    warnings.length ||
    root.length !== 1 ||
    root[0].durationUs !== durationUs ||
    root[0].startOffsetUs !== 0 ||
    durationUs <= 0 ||
    rootStartMs > Date.now() ||
    spans.some(
      (s) =>
        s.durationUs === null || s.startOffsetUs < 0 || s.startOffsetUs + s.durationUs > durationUs,
    )
  ) {
    return null;
  }
  const children = spans
    .filter((s) => s.parentId === root[0].spanId)
    .sort((a, b) => a.startOffsetUs - b.startOffsetUs);
  let end = 0;
  let covered = 0;
  for (const row of children) {
    const until = row.startOffsetUs + row.durationUs!;
    covered += Math.max(0, until - Math.max(end, row.startOffsetUs));
    end = Math.max(end, until);
  }
  const errors = spans
    .filter((s) => s.status === 'ERROR')
    .sort((a, b) => a.startOffsetUs - b.startOffsetUs || a.spanId.localeCompare(b.spanId));
  return {
    root: { spanId: root[0].spanId },
    earliest: errors[0] && { spanId: errors[0].spanId, service: errors[0].service },
    errorCount: errors.length,
    unknown: spans.filter((s) => s.status === 'UNSET').length,
    children: children.length,
    uncoveredUs: durationUs - covered,
  };
}
