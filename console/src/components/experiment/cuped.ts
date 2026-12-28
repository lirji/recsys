const fields = [
  'status',
  'users',
  'covariate_coverage',
  'theta',
  'adjusted_ctr',
  'lift_vs_base',
  'se',
  'z',
  'p_value',
  'significant',
  'variance_reduction',
  'crossover_users',
].map((field) => 'cuped_' + field);

const statusLabels = new Map([
  ['no_eligible_users', '没有符合条件的用户'],
  ['baseline_insufficient', '基线样本或协变量不足'],
  ['insufficient_users', '本桶用户或协变量不足'],
  ['insufficient_paired_users', '配对用户不足'],
  ['insufficient_variance', '差值标准误不足'],
  ['no_covariate_variance', '协变量没有有效方差'],
]);

function decimal(value: string | undefined) {
  if (!value || !/^[+-]?(?:\d+(?:\.\d*)?|\.\d+)(?:e[+-]?\d+)?$/i.test(value)) return NaN;
  const n = Number(value);
  return Number.isFinite(n) ? n : NaN;
}

type Raw = Record<string, string>;
type Model = { theta: number; varianceReduction: number; crossovers: number };
type Estimate = { mean: number; users: number; coverage: number; se: number };
type Comparison = { lift: number; z: number; p: number; significant: boolean };
export type AdjustedBucket = {
  bucket: string;
  baseline: boolean;
  reason?: string;
  estimate?: Estimate;
  comparison?: Comparison;
};
export type CupedReport = {
  rows: AdjustedBucket[];
  problem?: string;
  model?: Model;
};

function readModel(row: Raw): Model | undefined {
  const theta = decimal(row.cuped_theta);
  const varianceReduction = decimal(row.cuped_variance_reduction);
  const crossovers = decimal(row.cuped_crossover_users);
  if (
    !Number.isFinite(theta) ||
    !(varianceReduction <= 1) ||
    !Number.isSafeInteger(crossovers) ||
    crossovers < 0
  )
    return;
  return { theta, varianceReduction, crossovers };
}

function estimate(row: Raw): Estimate | undefined {
  const mean = decimal(row.cuped_adjusted_ctr);
  const users = decimal(row.cuped_users);
  const coverage = decimal(row.cuped_covariate_coverage);
  const se = decimal(row.cuped_se);
  if (
    !Number.isFinite(mean) ||
    !Number.isSafeInteger(users) ||
    users <= 0 ||
    users !== decimal(row.users) ||
    !(coverage >= 0 && coverage <= 1) ||
    !(se >= 0)
  )
    return;
  return { mean, users, coverage, se };
}

function comparison(row: Raw, control: Estimate, treatment: Estimate): Comparison | undefined {
  const lift = decimal(row.cuped_lift_vs_base);
  const p = decimal(row.cuped_p_value);
  const z = decimal(row.cuped_z);
  if (
    !(control.mean > 0) ||
    !(Math.hypot(control.se, treatment.se) > 0) ||
    !Number.isFinite(lift) ||
    !(p >= 0 && p <= 1) ||
    !Number.isFinite(z) ||
    !['true', 'false'].includes(row.cuped_significant)
  )
    return;
  // 均值与 lift 独立保留六位小数。按乘法误差界核对，避免小基线被相除放大。
  const expected = control.mean * (1 + lift);
  const tolerance = 0.00000051 * (1 + Math.abs(control.mean) + Math.abs(1 + lift));
  if (!Number.isFinite(expected) || Math.abs(treatment.mean - expected) > tolerance) return;
  return { lift, p, z, significant: row.cuped_significant === 'true' };
}

/** 原始组和调整组共用桶身份，不共用置信区间、阈值、p 值或显著性。 */
export function parseCuped(columns: string[], rows: Raw[]): CupedReport | undefined {
  if (!columns.some((field) => field.startsWith('cuped_'))) return;
  if (
    ![...fields, 'bucket', 'users', 'significant', 'lift_vs_base'].every((field) =>
      columns.includes(field),
    ) ||
    new Set(columns).size !== columns.length
  )
    return { rows: [], problem: '调整字段缺失或重复，请核对原报表。' };
  const bases = rows.filter((r) => r.cuped_lift_vs_base === '' && r.cuped_significant === '');
  const rawBases = rows.filter((r) => r.lift_vs_base === '' && r.significant === '');
  if (
    rows.some((r) => !r.bucket) ||
    new Set(rows.map((r) => r.bucket)).size !== rows.length ||
    bases.length !== 1 ||
    rawBases.length !== 1 ||
    bases[0] !== rawBases[0]
  )
    return { rows: [], problem: '分桶名称或基线不唯一，暂不展示调整结果。' };
  const applied = rows.filter((r) => r.cuped_status === 'applied');
  const model = applied.length ? readModel(applied[0]) : undefined;
  if (
    applied.some((r) => {
      const next = readModel(r);
      return (
        !model ||
        !next ||
        model.theta !== next.theta ||
        model.varianceReduction !== next.varianceReduction ||
        model.crossovers !== next.crossovers
      );
    })
  )
    return { rows: [], problem: '模型字段不完整或同一文件内不一致，暂不展示调整结果。' };
  const base = bases[0];
  const control = base.cuped_status === 'applied' ? estimate(base) : undefined;
  const buckets = rows.map((row): AdjustedBucket => {
    const item = { bucket: row.bucket, baseline: row === base };
    if (row.cuped_status !== 'applied')
      return { ...item, reason: statusLabels.get(row.cuped_status) ?? '调整状态未知' };
    const stats = estimate(row);
    if (!stats) return { ...item, reason: '调整字段无效' };
    if (item.baseline) return { ...item, estimate: stats };
    if (!control || control.mean <= 0)
      return {
        ...item,
        estimate: stats,
        reason: control ? '基线调整均值非正，不做相对比较' : '基线不可用',
      };
    const test = comparison(row, control, stats);
    return test
      ? { ...item, estimate: stats, comparison: test }
      : { ...item, estimate: stats, reason: '比较字段无效或不一致' };
  });
  return { rows: buckets, model: buckets.some((b) => b.estimate) ? model : undefined };
}
