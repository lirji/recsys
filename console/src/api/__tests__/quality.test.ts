import { it, expect } from 'vitest';
import { profile, eventWindow } from '../quality';
import { incidentSearch } from '../incidents';

function inspect(rows: string[][]) {
  return profile({
    category: 'data-quality',
    fileName: 'data-quality-a.csv',
    columns: ['metric', 'value'],
    rows: [['rule_version', 'behavior-v1'], ...rows],
  });
}

it('质量比例保留分母、空样本与缺口，拒绝矛盾和重复键', () => {
  expect(
    inspect([
      ['sample_count', '10'],
      ['duplicate_count', '0'],
    ]),
  ).toMatchObject({ missing: '未检查', duplicates: '0.00%' });
  expect(
    inspect([
      ['sample_count', '0'],
      ['duplicate_count', '0'],
    ]).duplicates,
  ).toBe('无样本');
  expect(
    inspect([
      ['sample_count', '10'],
      ['duplicate_count', '2'],
      ['missing_count', '9'],
    ]).missing,
  ).toBe('待核实');
  expect(
    inspect([
      ['sample_count', '5'],
      ['duplicate_count', '0'],
      ['duplicate_count', '1'],
    ]).duplicates,
  ).toBe('未检查');
  expect(
    inspect([
      ['sample_count', '5'],
      ['missing_count', '1'],
      ['profile_status', 'FAILED'],
    ]),
  ).toMatchObject({ missing: '未检查', failed: true });
  expect(inspect([['cutoff_ms', '999999999999999999999']]).cutoff).toBeNull();
});

it('质量信号时间窗不截断毫秒，事件页按同一来源和时点核对', () => {
  const ts = 1798761600543;
  const p = new URL(eventWindow(ts, 'data-quality'), 'http://localhost').searchParams;
  expect(incidentSearch(p)).toMatchObject({
    invalid: false,
    atMs: ts,
    filter: { source: 'data-quality', fromMs: ts - 900000, toMs: ts },
  });
});
