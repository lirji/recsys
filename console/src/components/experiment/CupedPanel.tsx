import { Alert, Card, Tag } from 'antd';
import type { AbBucketRow } from './abReport';
import type { CupedReport } from './cuped';

const rate = (v: number) => (Number.isFinite(v) ? (v * 100).toFixed(3) + '%' : '未知');

export default function CupedPanel({ report, raw }: { report?: CupedReport; raw: AbBucketRow[] }) {
  if (!report || report.problem)
    return (
      <Alert
        type="info"
        showIcon
        message={report?.problem ?? '此文件没有 CUPED 结果，请切换至原始统计。'}
      />
    );
  const { model, rows } = report;
  return (
    <Card title="CUPED 调整">
      <div className="obs-page">
        <div className="action-note">
          以用户首次曝光所在桶归组（ITT）。覆盖率按有协变量的曝光计算，调整均值可能超出 0% 至 100%。
          调整后的显著性由离线作业给出，仅比较完整分桶。
        </div>
        {model && (
          <div className="obs-grid">
            <div>
              模型系数 θ<br />
              <strong>{model.theta}</strong>
            </div>
            <div>
              {model.varianceReduction < 0 ? '方差增加' : '方差降低'}
              <br />
              <strong>{rate(Math.abs(model.varianceReduction))}</strong>
            </div>
            <div>
              跨桶用户（全文件）
              <br />
              <strong>{model.crossovers}</strong>
            </div>
            <div>
              可比较的分桶
              <br />
              <strong>{rows.filter((r) => r.comparison).length}</strong>
            </div>
          </div>
        )}
        {rows.map(({ bucket, baseline, reason, estimate, comparison }, index) => (
          <section className="cuped-row" aria-label={bucket} key={bucket}>
            <div className="catalog-links">
              <strong className="mono">{bucket}</strong>
              {baseline && <Tag>基线</Tag>}
              {comparison && (
                <Tag color={comparison.significant ? 'blue' : 'default'}>
                  {comparison.significant ? '调整后显著' : '调整后不显著'}
                </Tag>
              )}
            </div>
            <dl>
              <div>
                <dt>原始 CTR</dt>
                <dd>{rate(raw[index].ctr)}</dd>
              </div>
              {estimate && (
                <>
                  <div>
                    <dt>调整均值</dt>
                    <dd>{rate(estimate.mean)}</dd>
                  </div>
                  <div>
                    <dt>用户数</dt>
                    <dd>{estimate.users}</dd>
                  </div>
                  <div>
                    <dt>曝光覆盖率</dt>
                    <dd>{rate(estimate.coverage)}</dd>
                  </div>
                  <div>
                    <dt>标准误</dt>
                    <dd>{estimate.se}</dd>
                  </div>
                </>
              )}
              {comparison && (
                <>
                  <div>
                    <dt>相对基线</dt>
                    <dd>
                      {comparison.lift > 0 ? '+' : ''}
                      {rate(comparison.lift)}
                    </dd>
                  </div>
                  <div>
                    <dt>z 值</dt>
                    <dd>{comparison.z}</dd>
                  </div>
                  <div>
                    <dt>p 值</dt>
                    <dd>{comparison.p}</dd>
                  </div>
                </>
              )}
            </dl>
            {reason && <span className="action-note">{reason}</span>}
          </section>
        ))}
      </div>
    </Card>
  );
}
