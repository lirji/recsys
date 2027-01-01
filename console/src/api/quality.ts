import { inspectDataQuality } from '../components/reports/dataQualityStatus';
import type { ReportTable } from './types';
import { tableToObjects } from './report';

export function profile(table: ReportTable) {
  const rows = tableToObjects(table);
  function single(key: string) {
    const found = rows.filter((r) => r.metric === key);
    return found.length === 1 ? found[0].value : undefined;
  }
  function count(key: string) {
    const raw = single(key);
    return raw && /^\d+$/.test(raw) && Number.isSafeInteger(Number(raw)) ? Number(raw) : undefined;
  }
  const n = count('sample_count'),
    missing = count('missing_count'),
    duplicates = count('duplicate_count');
  const failed = rows.some((r) => r.metric === 'profile_status' && r.value === 'FAILED');
  const valid = single('rule_version') === 'behavior-v1' && !failed;
  const rate = (value?: number) =>
    !valid || value === undefined
      ? '未检查'
      : n === 0
        ? '无样本'
        : !n || value > n || (missing ?? 0) + (duplicates ?? 0) > n
          ? '待核实'
          : ((100 * value) / n).toFixed(2) + '%';
  const cutoff = count('cutoff_ms');
  const inspection = inspectDataQuality(table);
  const limits = ['min_coverage', 'max_ece', 'max_psi'].map((k) => single(k) ?? '未知');
  return {
    n,
    missing: rate(missing),
    duplicates: rate(duplicates),
    cutoff: valid && cutoff && cutoff <= 8640000000000000 ? cutoff : null,
    maxAgeMinutes: valid ? count('max_age_minutes') : undefined,
    rule: single('rule_version'),
    limits,
    failed,
    ...inspection,
  };
}

export function eventWindow(at: number, source: string) {
  const end = at;
  return (
    '/alerts?' +
    new URLSearchParams({
      tab: 'incidents',
      source,
      fromMs: String(Math.max(0, end - 900000)),
      toMs: String(end),
      atMs: String(end),
    })
  );
}
