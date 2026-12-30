import { Alert, Space, Table, Tag } from 'antd';
import { BarChartOutlined, TableOutlined } from '@ant-design/icons';
import type { ReportTable } from '../../../api/types';
import ReportBasis from '../../experiment/ReportBasis';
import { parseAbTable, type AbBucketRow } from '../../experiment/abReport';
import AbCtrChart from '../../experiment/AbCtrChart';
import CliCommandCard from '../CliCommandCard';
import CollapsibleCard from '../../CollapsibleCard';
import { ACCENTS } from '../../../theme/tokens';

const pct = (n: number) => (Number.isFinite(n) ? (n * 100).toFixed(3) + '%' : '—');
const numberText = (n: number) => (Number.isFinite(n) ? String(n) : '—');

export default function AbViz({ table }: { table: ReportTable }) {
  const report = parseAbTable(table);
  return (
    <ReportBasis report={report} file={table.fileName}>
      <Space direction="vertical" size={16} style={{ width: '100%' }}>
        {!report.evidence && (
          <CliCommandCard job="ab-report" note="分桶点击率、置信区间与显著性检验" />
        )}
        {!report.evidence && !report.hasSignificance && (
          <Alert
            type="info"
            showIcon
            message="比较条件不足，仅展示观测值。请核对分桶、基线与统计字段。"
          />
        )}
        {report.rows.some((row) => Number.isFinite(row.ctr)) && (
          <CollapsibleCard
            title={
              report.hasSignificance
                ? '逐桶 CTR (%) · Wilson CI · ★ 表示相对基线显著'
                : '逐桶 CTR (%)'
            }
            icon={<BarChartOutlined />}
            accent={ACCENTS.rank}
          >
            <AbCtrChart {...report} fileName="ab-report-ctr.png" />
          </CollapsibleCard>
        )}
        <CollapsibleCard
          title="分桶明细"
          icon={<TableOutlined />}
          accent={ACCENTS.rerank}
          defaultOpen={!!report.evidence}
        >
          <Table<AbBucketRow>
            size="small"
            rowKey="bucket"
            pagination={false}
            dataSource={report.rows}
            scroll={{ x: 'max-content' }}
            columns={[
              { title: 'bucket', dataIndex: 'bucket' },
              { title: '曝光', dataIndex: 'impressions', render: numberText },
              { title: '点击', dataIndex: 'clicks', render: numberText },
              { title: 'CTR', dataIndex: 'ctr', render: pct },
              {
                title: '置信区间',
                key: 'ci',
                render: (_, r) =>
                  report.hasSignificance ? `[${pct(r.ciLow)}, ${pct(r.ciHigh)}]` : '—',
              },
              { title: 'lift', dataIndex: 'lift', render: pct },
              {
                title: 'p',
                dataIndex: 'pValue',
                render: (_, r) => (r.isBaseline ? '—' : numberText(r.pValue)),
              },
              {
                title: '显著',
                key: 'sig',
                render: (_, r) =>
                  r.isBaseline ? (
                    <Tag>基线</Tag>
                  ) : r.significant === null ? (
                    '—'
                  ) : r.significant ? (
                    '是'
                  ) : (
                    '否'
                  ),
              },
              {
                title: '最小样本/臂',
                key: 'sample',
                render: (_, r) => (r.minSampleInf ? '∞' : numberText(r.minSample)),
              },
            ]}
          />
        </CollapsibleCard>
      </Space>
    </ReportBasis>
  );
}
