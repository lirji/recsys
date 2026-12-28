import { expect, it } from 'vitest';
import type { ReportTable } from '../../../api/types';
import { parseAbTable } from '../../experiment/abReport';

function table(): ReportTable {
  return {
    fileName: 'ab-report-test.csv',
    category: 'ab-report',
    columns:
      'bucket impressions clicks ctr ctr_ci_low ctr_ci_high users lift_vs_base p_value significant cuped_status cuped_users cuped_covariate_coverage cuped_theta cuped_adjusted_ctr cuped_lift_vs_base cuped_se cuped_z cuped_p_value cuped_significant cuped_variance_reduction cuped_crossover_users'.split(
        ' ',
      ),
    rows: [
      'A,10000,1000,0.1,0.09,0.11,500,,1,,applied,500,0.6,0.3,0.15,,0.03,0,1,,-0.05,3'.split(','),
      'B,10000,1200,0.12,0.11,0.13,500,0.2,0.001,true,applied,500,0.5,0.3,0.12,-0.2,0.04,-0.6,0.548506,false,-0.05,3'.split(
        ',',
      ),
    ],
  };
}
it('原始显著提高、调整不显著且方向相反时各自独立，模型元数据只保留一次', () => {
  const { rows, cuped } = parseAbTable(table());
  expect(rows[1]).toMatchObject({ significant: true, lift: 0.2 });
  expect(cuped?.rows[1]).toMatchObject({
    estimate: { mean: 0.12, coverage: 0.5, users: 500 },
    comparison: { lift: -0.2, significant: false },
  });
  expect(cuped?.model).toEqual({ theta: 0.3, varianceReduction: -0.05, crossovers: 3 });
  expect(cuped?.rows[0].comparison).toBeUndefined();
});
it.each([
  'no_eligible_users',
  'baseline_insufficient',
  'insufficient_users',
  'insufficient_paired_users',
  'insufficient_variance',
  'no_covariate_variance',
  'future',
])('%s 即使带数也不比较', (status) => {
  const t = table();
  t.rows[1][10] = status;
  const { cuped, hasSignificance } = parseAbTable(t);
  expect(hasSignificance).toBe(true);
  expect(cuped?.rows[1].reason).toBeTruthy();
  expect(cuped?.rows[1].estimate).toBeUndefined();
  expect(cuped?.rows[1].comparison).toBeUndefined();
});
it.each([
  [18, '2'],
  [17, 'NaN'],
  [19, 'False'],
  [11, '1.2'],
  [12, '-0.1'],
  [12, ''],
  [14, '0x10'],
  [15, '0.5'],
  [16, '-0.2'],
  [20, '-0.50'],
  [21, '5'],
] as const)('拒绝损坏的第 %s 列或矛盾模型 %s', (index, value) => {
  const t = table();
  t.rows[1][index] = value;
  expect(parseAbTable(t).cuped?.rows[1]?.comparison).toBeUndefined();
});
it('缺少列、重复基线和非正基线禁用调整推断，不把调整均值截断到概率区间', () => {
  const t = table();
  t.rows[0][14] = '-0.1';
  t.rows[1][14] = '1.2';
  const r = parseAbTable(t);
  expect(r.cuped?.rows[0].estimate?.mean).toBe(-0.1);
  expect(r.cuped?.rows[1].estimate?.mean).toBe(1.2);
  expect(r.cuped?.rows[1].comparison).toBeUndefined();
  t.rows[1][15] = '';
  t.rows[1][19] = '';
  expect(parseAbTable(t).cuped?.problem).toMatch(/基线/);
  t.columns.pop();
  expect(parseAbTable(t).cuped?.problem).toMatch(/缺失/);
  expect(parseAbTable(t).hasSignificance).toBe(true);
});
