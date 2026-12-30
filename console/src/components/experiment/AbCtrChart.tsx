import EBar from '../charts/EBar';
import EErrorBar from '../charts/EErrorBar';
import { ACCENTS } from '../../theme/tokens';
import type { AbReportData } from './abReport';

const pct = (n: number) => +(n * 100).toFixed(3);

/** 区间与比较字段不足时只画柱。缺测留白，不能用零值或零宽区间替代。 */
export default function AbCtrChart({
  rows,
  hasSignificance,
  fileName,
}: Pick<AbReportData, 'rows' | 'hasSignificance'> & { fileName: string }) {
  if (!rows.some((row) => Number.isFinite(row.ctr))) return null;
  const categories = rows.map((r) => r.bucket);
  if (!hasSignificance)
    return (
      <EBar
        categories={categories}
        series={[
          { name: 'CTR%', data: rows.map((r) => (Number.isFinite(r.ctr) ? pct(r.ctr) : null)) },
        ]}
        yName="%"
      />
    );
  const base = rows.findIndex((r) => r.isBaseline);
  return (
    <EErrorBar
      categories={categories}
      values={rows.map((r) => pct(r.ctr))}
      low={rows.map((r) => pct(r.ciLow))}
      high={rows.map((r) => pct(r.ciHigh))}
      markers={rows.map((r) => (r.isBaseline ? '基线' : r.significant ? '★ 显著' : null))}
      barName="CTR%"
      yName="%"
      height={340}
      fileName={fileName}
      baselineValue={base >= 0 ? pct(rows[base].ctr) : undefined}
      highlightIndex={base >= 0 ? base : undefined}
      highlightColor={ACCENTS.rank}
    />
  );
}
