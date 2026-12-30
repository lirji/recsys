import { visibleEvidence } from './visibleEvidence';
import { parseCuped, type CupedReport } from './cuped';
import { useQuery } from '@tanstack/react-query';
import {
  getReportFile,
  getReportIndex,
  num,
  tableToObjects,
  vizCategoryOf,
} from '../../api/report';
import type { ReportTable, ReportFileInfo } from '../../api/types';

// 只读复用 src/api/report.ts —— 不改后端契约。
// ab-report CSV 列(由离线 AbReportJob 写出,与 AbStats/AbViz 同源):
//   bucket,impressions,clicks,ctr,ctr_ci_low,ctr_ci_high,users,lift_vs_base,z,p_value,significant,min_sample_per_arm
// 旧格式只有 bucket,impressions,clicks,ctr,users(无 CI/显著性)—— 按列在与否降级。
// significant 空=基线桶;'true'=显著;'false'=不显著。lift/min_sample 在基线桶留空;min_sample 可为 'inf'。

export interface AbBucketRow {
  bucket: string;
  impressions: number;
  clicks: number;
  ctr: number;
  ciLow: number; // NaN 表示无 CI 列(旧格式)
  ciHigh: number;
  users: number;
  lift: number; // 相对基线的比例(如 0.05=+5%);基线桶为 NaN
  pValue: number; // NaN 表示无
  significant: boolean | null; // null=基线桶或无显著性列
  minSample: number; // 检测该 lift 的每臂最小样本量;NaN 表示无/inf
  minSampleInf: boolean; // true 表示原值为 'inf'(该 lift 太小,不可行)
  isBaseline: boolean; // 基线桶:曝光最多或 --baseline 指定;lift/significant 均空
}

export interface AbReportData {
  file: ReportFileInfo | null; // null=index 里没有 ab-report(还没跑过作业)
  rows: AbBucketRow[];
  missingFile?: boolean;
  cuped?: CupedReport;
  evidence?: ReturnType<typeof visibleEvidence>;
  hasSignificance: boolean; // 报表是否带 CI/显著性列(新格式)
}

function parseRow(o: Record<string, string>): AbBucketRow {
  const sigRaw = o.significant;
  const liftRaw = o.lift_vs_base;
  const minRaw = o.min_sample_per_arm;
  const sigEmpty = sigRaw === undefined || sigRaw === '';
  const liftEmpty = liftRaw === undefined || liftRaw === '';
  return {
    bucket: o.bucket ?? '(none)',
    impressions: num(o.impressions),
    clicks: num(o.clicks),
    ctr: num(o.ctr),
    ciLow: num(o.ctr_ci_low),
    ciHigh: num(o.ctr_ci_high),
    users: num(o.users),
    lift: num(o.lift_vs_base),
    pValue: num(o.p_value),
    significant: sigEmpty ? null : sigRaw === 'true',
    minSample: minRaw === 'inf' ? NaN : num(o.min_sample_per_arm),
    minSampleInf: minRaw === 'inf',
    // 新格式里 significant+lift 同时为空即基线桶;旧格式无显著性概念,不标基线。
    isBaseline: sigEmpty && liftEmpty,
  };
}

// AbReportJob 使用六位小数。仅在基线唯一、分母有效且推断字段完整时展示结论。
// 不重算显著性阈值，作业可自定义 alpha，同一文件在三个入口必须得到相同判定。
export function parseAbTable(table: ReportTable) {
  const objects = tableToObjects(table).map((row) =>
    Object.fromEntries(Object.entries(row).map(([key, value]) => [key, value.trim()])),
  );
  const rows = objects.map(parseRow);
  const evidence = visibleEvidence(table.columns, objects);
  const bases = rows.filter((r) => r.isBaseline);
  const base = bases[0];
  const hasSignificance =
    !evidence &&
    table.columns.includes('bucket') &&
    new Set(table.columns).size === table.columns.length &&
    rows.length >= 2 &&
    bases.length === 1 &&
    base.ctr > 0 &&
    new Set(rows.map((r) => r.bucket)).size === rows.length &&
    rows.every((r, i) => {
      const valid =
        r.bucket.trim() &&
        Number.isSafeInteger(r.impressions) &&
        r.impressions > 0 &&
        Number.isSafeInteger(r.clicks) &&
        r.clicks >= 0 &&
        r.clicks <= r.impressions &&
        Math.abs(r.ctr - r.clicks / r.impressions) <= 0.000001 &&
        r.ciLow >= 0 &&
        r.ciLow <= r.ctr &&
        r.ciHigh >= r.ctr &&
        r.ciHigh <= 1;
      if (!valid) return false;
      if (r.isBaseline) return true;
      const expected = r.clicks / r.impressions / (base.clicks / base.impressions) - 1;
      return (
        ['true', 'false'].includes(objects[i].significant) &&
        r.pValue >= 0 &&
        r.pValue <= 1 &&
        Math.abs(expected - r.lift) <= 0.000001
      );
    });
  if (!hasSignificance) {
    for (const row of rows) {
      row.significant = null;
      row.isBaseline = false;
      row.lift = row.pValue = row.minSample = row.ciLow = row.ciHigh = NaN;
      row.minSampleInf = false;
      if (evidence?.warning || !(row.ctr >= 0 && row.ctr <= 1 && row.impressions > 0))
        row.ctr = NaN;
    }
  }
  return {
    rows,
    hasSignificance,
    evidence,
    cuped: evidence ? undefined : parseCuped(table.columns, objects),
  };
}

export function useAbReport(selected?: string) {
  return useQuery<AbReportData>({
    queryKey: ['ab-report', selected || null],
    queryFn: async () => {
      const index = await getReportIndex();
      const abFiles = index
        .filter((f) => vizCategoryOf(f.fileName) === 'ab-report')
        .sort((a, b) => b.modifiedAt - a.modifiedAt || b.fileName.localeCompare(a.fileName));
      const file = selected ? abFiles.find((f) => f.fileName === selected) : abFiles[0];
      if (!file) return { file: null, missingFile: !!selected, rows: [], hasSignificance: false };
      const table = await getReportFile(file.fileName);
      return { file, ...parseAbTable(table) };
    },
    staleTime: 60_000,
    retry: 1,
  });
}

export interface VariantOnlineStat {
  impressions: number;
  clicks: number;
  ctr: number; // NaN 表示曝光为 0
  buckets: number; // 命中的完整分桶数(该变体跨其它层组合出多个桶)
  anySignificant: boolean; // 命中桶里是否有任一相对基线显著
}

// best-effort join:ab-report 按<b>完整</b>分桶(如 recall:base;rank:onnx;rerank:mmr)聚合,
// 而实验变体只是其中一层的一个 token(层:变体)。故对每个(层,变体)找 bucket 里含该 token 的所有桶,
// 跨桶聚合曝光/点击得该变体的边际在线 CTR。命名对不上(无匹配 token)→ 返回 null,由调用方标"无匹配"。
export function variantOnlineStat(
  rows: AbBucketRow[],
  layer: string,
  variant: string,
): VariantOnlineStat | null {
  const token = `${layer}:${variant}`;
  const matched = rows.filter((r) => r.bucket.split(';').some((t) => t.trim() === token));
  if (matched.length === 0) return null;
  const impressions = matched.reduce((s, r) => s + r.impressions, 0);
  const clicks = matched.reduce((s, r) => s + r.clicks, 0);
  return {
    impressions,
    clicks,
    ctr: impressions > 0 ? clicks / impressions : NaN,
    buckets: matched.length,
    anySignificant: matched.some((r) => r.significant === true),
  };
}

export function significantBuckets(rows: AbBucketRow[]): AbBucketRow[] {
  return rows.filter((r) => r.significant === true);
}
