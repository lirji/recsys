import { describe, it, expect } from 'vitest';
import type { ReportTable } from '../../../api/types';
import { parseAbTable, variantOnlineStat } from '../../experiment/abReport';
import { qualitySeries, sumMeasurements } from '../trendValues';

const ab: ReportTable = {
  fileName: 'ab-report-a.csv',
  category: 'ab-report',
  columns:
    'bucket,impressions,clicks,ctr,ctr_ci_low,ctr_ci_high,users,lift_vs_base,p_value,significant'.split(
      ',',
    ),
  rows: [
    ['rank:A', '10000', '1000', '0.1', '0.09', '0.11', '500', '', '1', ''],
    ['rank:B', '10000', '1200', '0.12', '0.11', '0.13', '500', '0.2', '0.001', 'true'],
  ],
};

describe('A/B 报表的比较条件', () => {
  it('仅唯一有效基线和明确的显著性才可用于结论', () => {
    const parsed = parseAbTable(ab);
    expect(parsed.hasSignificance).toBe(true);
    expect(parsed.rows.map((r) => r.isBaseline)).toEqual([true, false]);
    expect(variantOnlineStat(parsed.rows, 'rank', 'B')?.anySignificant).toBe(true);
  });
  it.each(['旧五列', '单桶', '零基线', '重复基线', '坏布尔值', '空置信区间', '矛盾提升', '重复桶'])(
    '%s 保留观测值并禁用推断',
    (kind) => {
      const t = structuredClone(ab);
      switch (kind) {
        case '旧五列':
          t.columns = ['bucket', 'impressions', 'clicks', 'ctr', 'users'];
          t.rows = t.rows.map((r) => [...r.slice(0, 4), r[6]]);
          break;
        case '单桶':
          t.rows.pop();
          break;
        case '零基线':
          t.rows[0].splice(2, 3, '0', '0', '0');
          break;
        case '重复基线':
          t.rows.push(['rank:C', ...t.rows[0].slice(1)]);
          break;
        case '坏布尔值':
          t.rows[1][9] = 'bad';
          break;
        case '空置信区间':
          t.rows[1][5] = '';
          break;
        case '矛盾提升':
          t.rows[1][7] = '0.9';
          break;
        case '重复桶':
          t.rows[1][0] = 'rank:A';
      }
      const parsed = parseAbTable(t);
      expect(parsed.hasSignificance).toBe(false);
      expect(
        parsed.rows.every((r) => r.significant === null && !r.isBaseline && Number.isNaN(r.lift)),
      ).toBe(true);
      expect(parsed.rows[0].ctr).toBe(kind === '零基线' ? 0 : 0.1);
    },
  );
});

it('失败检查留空，不同窗口分列，实测零仍为零', () => {
  const quality = (status: string, days: string): ReportTable => ({
    fileName: 'data-quality-a.csv',
    category: 'data-quality',
    columns: ['metric', 'value'],
    rows: [
      ['check_category_status', status],
      ['category_psi_' + days + 'd', '0'],
      ['pctr_ece', '0'],
      ['check_calibration_status', status],
    ],
  });
  const series = qualitySeries([
    quality('PASSED', '7'),
    quality('FAILED', '7'),
    quality('PASSED', '30'),
  ]);
  expect(series.find((s) => s.name === 'pctr_ece')?.data).toEqual([0, null, 0]);
  expect(series.find((s) => s.name === 'category_psi_7d')?.data).toEqual([0, null, null]);
  expect(series.find((s) => s.name === 'category_psi_30d')?.data).toEqual([null, null, 0]);
  expect(sumMeasurements([], 'n')).toBeNull();
  expect(sumMeasurements([{ n: '2' }, { n: ' ' }], 'n')).toBeNull();
  expect(sumMeasurements([{ n: '0' }], 'n')).toBe(0);
});
