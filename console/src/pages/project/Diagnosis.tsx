import { Link, useLocation, useSearchParams } from 'react-router-dom';
import { useQuery } from '@tanstack/react-query';
import { Alert, Button, Card, Empty, Grid, Table, Tag } from 'antd';
import { ReloadOutlined } from '@ant-design/icons';
import { getDiagnosis } from '../../api/diagnosis';
import { levelFilter, sourceFilter, sourceNames } from '../../api/alerts';
import { toApiError } from '../../api/errors';
import Readiness from '../../components/jobs/Readiness';
import { features } from '../../config/features';
import PageHeader from '../../components/PageHeader';
import { ChartSkeleton } from '../../components/Skeletons';
import { ACCENTS } from '../../theme/tokens';
import type { DiagnosisCheck } from '../../api/types';

function statusColor(s: string): string {
  const u = s.toUpperCase();
  if (u === 'PASS' || u === 'UP') return 'success';
  if (u === 'FAIL' || u === 'ERROR' || u === 'DOWN') return 'error';
  if (u === 'WARN' || u === 'UNKNOWN') return 'warning';
  return 'blue';
}
const fmtTs = (ms: number) => new Date(ms).toLocaleString();

export default function Diagnosis() {
  const [params, setParams] = useSearchParams();
  const compact = Grid.useBreakpoint().md === false;
  const { state } = useLocation();
  const observed = Number(params.get('observed') ?? state?.observed);
  const source = sourceFilter(params.get('source'));
  const all = params.get('all') === '1';
  const origin = new URLSearchParams();
  const filter = sourceFilter(params.get('filter'));
  const level = levelFilter(params.get('level'));
  if (filter) origin.set('source', filter);
  if (level) origin.set('level', level);
  const query = useQuery({
    queryKey: ['diagnosis', source, observed || 0],
    queryFn: ({ signal }) => getDiagnosis(signal),
    refetchOnMount: 'always',
    staleTime: 0,
    gcTime: 0,
  });
  const report = query.isSuccess ? query.data : undefined;
  const checks =
    source && !all
      ? report?.checks.filter(
          (c) => c.key === source || (source === 'service' && c.key.startsWith('service:')),
        )
      : report?.checks;
  const toggle = () => {
    const next = new URLSearchParams(params);
    if (all) next.delete('all');
    else next.set('all', '1');
    setParams(next, { replace: true });
  };
  return (
    <div className="obs-page">
      <PageHeader
        title="一键诊断"
        accent={ACCENTS.gsp}
        description="每次进入重新检查。总判定覆盖全部检查项，信号时刻与本次诊断时刻分别显示。"
        extra={
          <Button
            icon={<ReloadOutlined />}
            loading={query.isFetching}
            onClick={() => void query.refetch()}
          >
            重新诊断
          </Button>
        }
      />
      {features.quality && (
        <div className="obs-line">
          <Link to="/data-quality">核对质量检查</Link>
          {features.jobRuns && <Link to="/reports/release-audit?state=FAILED">排查失败作业</Link>}
          <span>当前检查不能还原历史请求，缺少采样或版本证据时无法归因。</span>
        </div>
      )}
      {features.readiness && <Readiness />}
      {source && (
        <div className="obs-line">
          <strong>来源 {sourceNames[source]}</strong>
          {Number.isSafeInteger(observed) && observed > 0 && observed <= 8640000000000000 && (
            <span>信号时刻 {fmtTs(observed)}</span>
          )}
          <Button onClick={toggle}>{all ? '仅看来源' : '全部检查'}</Button>
          <Link
            to={
              params.get('origin') === 'alerts'
                ? '/alerts' + (origin.size ? '?' + origin : '')
                : '/observability'
            }
          >
            {params.get('origin') === 'alerts' ? '返回告警' : '返回链路观测'}
          </Link>
        </div>
      )}
      {query.isError ? (
        <Alert showIcon type="error" message={toApiError(query.error).message} />
      ) : !report ? (
        <ChartSkeleton height={320} />
      ) : (
        <>
          <div className="obs-panel">
            <div className="obs-line">
              <h2>总判定</h2>
              <Tag color={statusColor(report.overall)}>{report.overall}</Tag>
              <span>诊断时刻 {fmtTs(report.checkedAt)}</span>
            </div>
          </div>
          <Card title={`检查项 (${checks?.length ?? 0})`} size="small">
            {!checks?.length ? (
              <Empty description="没有匹配的检查项" />
            ) : (
              <Table<DiagnosisCheck>
                rowKey="key"
                size="small"
                pagination={false}
                scroll={compact ? undefined : { x: 620 }}
                dataSource={checks}
                columns={
                  compact
                    ? [
                        {
                          title: '检查与明细',
                          key: 'check',
                          render: (_, row) => (
                            <div className="catalog-mobile">
                              <div>
                                <Tag color={statusColor(row.status)}>{row.status}</Tag>
                                <strong>{row.name}</strong>
                              </div>
                              <span>{row.detail}</span>
                            </div>
                          ),
                        },
                      ]
                    : [
                        { title: '检查', dataIndex: 'name', width: 220 },
                        {
                          title: '状态',
                          dataIndex: 'status',
                          width: 100,
                          render: (s: string) => <Tag color={statusColor(s)}>{s}</Tag>,
                        },
                        { title: '明细', dataIndex: 'detail' },
                      ]
                }
              />
            )}
          </Card>
        </>
      )}
    </div>
  );
}
