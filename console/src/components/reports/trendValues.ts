import { num } from '../../api/report';
import type { ReportTable } from '../../api/types';
import { inspectDataQuality } from './dataQualityStatus';

/** 复用单份报表的可用性判定，保留失败位置，不跨窗口拼接 PSI。 */
export function qualitySeries(tables: ReportTable[]) {
  const reports = tables.map(inspectDataQuality);
  const windows = new Set(reports.flatMap((r) => (r.psiKey ? [r.psiKey] : [])));
  const columns = ['item_embedding_coverage', 'user_embedding_coverage', 'pctr_ece', ...windows];
  return columns.map((name) => ({
    name,
    data: reports.map((r) => {
      if (name === 'item_embedding_coverage')
        return r.canVisualize('embedding') ? r.itemCoverage : null;
      if (name === 'user_embedding_coverage')
        return r.canVisualize('embedding') ? r.userCoverage : null;
      if (name === 'pctr_ece') return r.canVisualize('calibration') ? r.ece : null;
      return r.psiKey === name && r.canVisualize('category') ? r.psi : null;
    }),
  }));
}

export function sumMeasurements(rows: Record<string, string>[], key: string) {
  if (!rows.length) return null;
  const values = rows.map((o) => num(o[key]?.trim()));
  if (values.some((v) => !Number.isFinite(v))) return null;
  return +values.reduce((s, n) => s + n, 0).toFixed(2);
}
