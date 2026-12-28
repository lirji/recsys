import { http } from './client';
import { array, object, text, timestamp } from './contract';
import type { DiagnosisReport } from './types';

export async function getDiagnosis(signal?: AbortSignal): Promise<DiagnosisReport> {
  const { data } = await http.get<unknown>('/api/console/diagnosis', {
    signal,
    headers: { 'Cache-Control': 'no-cache' },
  });
  const report = object(data);
  return {
    overall: text(report.overall, 32),
    checkedAt: timestamp(report.checkedAt),
    checks: array(report.checks, 1000).map((raw) => {
      const row = object(raw);
      return {
        key: text(row.key, 256),
        name: text(row.name, 512),
        status: text(row.status, 32),
        detail: row.detail == null || row.detail === '' ? '—' : text(row.detail, 4096),
      };
    }),
  };
}
