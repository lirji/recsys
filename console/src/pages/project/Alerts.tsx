import { useEffect, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { Link, useSearchParams } from 'react-router-dom';
import { Alert, Badge, Button, Empty, List, Select, Tabs, Tag } from 'antd';
import {
  alertChanges,
  alertLevels,
  alertSources,
  getAlerts,
  levelFilter,
  sourceFilter,
  sourceNames,
} from '../../api/alerts';
import { toApiError } from '../../api/errors';
import PageHeader from '../../components/PageHeader';
import { ChartSkeleton } from '../../components/Skeletons';
import { eventWindow } from '../../api/quality';
import IncidentList from '../../components/observability/IncidentList';
import { features } from '../../config/features';
import { ACCENTS } from '../../theme/tokens';

type Snapshot = { at: number; rows: Awaited<ReturnType<typeof getAlerts>> };
const time = (t: number) => new Date(t).toLocaleString();
export default function Alerts() {
  const [params, setParams] = useSearchParams();
  const incidents = features.incidents && params.get('tab') === 'incidents';
  const source = sourceFilter(params.get('source'));
  const level = levelFilter(params.get('level'));
  const change = (key: string, value: string) => {
    const next = new URLSearchParams(params);
    if (value) next.set(key, value);
    else next.delete(key);
    setParams(next, { replace: true });
  };
  const query = useQuery({
    queryKey: ['alerts'],
    queryFn: ({ signal }) => getAlerts(signal),
    enabled: !incidents,
    refetchInterval: 30000,
    refetchOnMount: 'always',
    gcTime: 0,
    staleTime: 0,
    structuralSharing: false,
  });
  const [snapshots, setSnapshots] = useState<Snapshot[]>([]);
  const rows = query.isSuccess ? query.data : undefined;
  const at = query.dataUpdatedAt;
  useEffect(() => {
    if (query.isError) {
      setSnapshots([]);
      return;
    }
    if (rows && !incidents) {
      setSnapshots((prev) => (prev[0]?.rows === rows ? prev : [{ at, rows }, ...prev.slice(0, 1)]));
    }
  }, [at, incidents, query.isError, rows]);
  const matches = (row: { level: string; source: string }) =>
    (!source || source === row.source) && (!level || row.level === level);
  const filtered = rows?.filter(matches) ?? [];
  const changes =
    snapshots.length === 2 && snapshots[0].rows === rows
      ? alertChanges(snapshots[1].rows, snapshots[0].rows).filter(matches)
      : undefined;
  const diagnosis = (row: Snapshot['rows'][number]) => {
    const search = new URLSearchParams({
      source: row.source,
      observed: String(row.ts),
      origin: 'alerts',
    });
    if (source) search.set('filter', source);
    if (level) search.set('level', level);
    return '/diagnosis?' + search;
  };
  return (
    <div className="obs-page">
      <PageHeader
        title="告警面板"
        accent={ACCENTS.warn}
        description={
          incidents
            ? '按事件号核对状态、处理人和操作记录。'
            : '每 30 秒读取一次服务、数据质量和延迟信号。数量变化仅反映当前快照。'
        }
        extra={
          !incidents && (
            <div className="obs-line">
              {rows ? (
                <>
                  <span>当前 ERROR</span>
                  <Badge
                    count={filtered.filter((a) => a.level === 'ERROR').length}
                    showZero
                    title="筛选后 ERROR 数"
                  />
                </>
              ) : (
                <span>{query.isError ? '告警数未知' : '读取中…'}</span>
              )}
              {!query.isError && (
                <Button loading={query.isFetching} onClick={() => void query.refetch()}>
                  刷新告警
                </Button>
              )}
            </div>
          )
        }
      />
      {features.incidents && (
        <Tabs
          activeKey={incidents ? 'incidents' : 'current'}
          items={[
            { key: 'current', label: '当前告警' },
            { key: 'incidents', label: '事件记录' },
          ]}
          onChange={(key) => change('tab', key === 'current' ? '' : key)}
        />
      )}
      {incidents ? (
        <IncidentList />
      ) : (
        <section className="obs-panel" aria-label="当前信号">
          <div className="obs-line">
            <Select
              aria-label="告警来源"
              value={source ?? ''}
              onChange={(v) => change('source', v)}
              options={[
                { label: '全部来源', value: '' },
                ...alertSources.map((value) => ({ label: sourceNames[value], value })),
              ]}
            />
            <Select
              aria-label="告警级别"
              value={level ?? ''}
              onChange={(v) => change('level', v)}
              options={[
                { label: '全部级别', value: '' },
                ...alertLevels.map((value) => ({ label: value, value })),
              ]}
            />
            <Button disabled={!source && !level} onClick={() => setParams({}, { replace: true })}>
              清除筛选
            </Button>
            {rows && (
              <span>
                匹配 {filtered.length} / {rows.length} 条 · 读取于 {time(at)}
              </span>
            )}
          </div>
          {(params.has('fromMs') || params.has('toMs')) && (
            <div className="action-note">此处展示当前信号，时间窗只适用于事件记录。</div>
          )}
          {changes && (
            <div className="obs-line" role="status">
              <span>与 {time(snapshots[1].at)} 的成功读取相比</span>
              {changes.length
                ? changes.map((x) => (
                    <Tag key={x.source + x.level}>
                      {sourceNames[x.source]} · {x.level} {x.before} → {x.after}
                    </Tag>
                  ))
                : '各组数量未变'}
            </div>
          )}
          {query.isError ? (
            <Alert
              action={
                <Button loading={query.isFetching} onClick={() => void query.refetch()}>
                  重试
                </Button>
              }
              type="error"
              showIcon
              message={toApiError(query.error).message}
            />
          ) : !rows ? (
            <ChartSkeleton height={280} />
          ) : !filtered.length ? (
            <Empty
              description={rows.length ? '筛选范围内没有告警' : '当前已取得的信号未发现告警'}
            />
          ) : (
            <List
              dataSource={filtered}
              renderItem={(a) => (
                <List.Item>
                  <div className="catalog-mobile">
                    <div className="obs-line">
                      <Tag
                        color={
                          a.level === 'ERROR' ? 'error' : a.level === 'WARN' ? 'warning' : 'blue'
                        }
                      >
                        {a.level}
                      </Tag>
                      <strong>{sourceNames[a.source]}</strong>
                      <time dateTime={new Date(a.ts).toISOString()}>信号时刻 {time(a.ts)}</time>
                    </div>
                    <span>{a.message}</span>
                    <div className="catalog-links">
                      {features.quality && a.source === 'data-quality' && (
                        <Link to="/data-quality">核对异常分布</Link>
                      )}
                      {features.series && features.quality && (
                        <Link
                          to={
                            '/observability?tab=history&range=15m&end=' +
                            Math.floor(a.ts / 1000) * 1000
                          }
                        >
                          同窗指标
                        </Link>
                      )}
                      <Link to={diagnosis(a)}>查看诊断</Link>
                      {a.source === 'data-quality' && (
                        <Link to="/reports/data-quality">质量报表</Link>
                      )}
                      {features.incidents && (
                        <Link
                          to={
                            features.quality
                              ? eventWindow(a.ts, a.source)
                              : '/alerts?tab=incidents&source=' + a.source
                          }
                        >
                          同源事件
                        </Link>
                      )}
                    </div>
                  </div>
                </List.Item>
              )}
            />
          )}
        </section>
      )}
    </div>
  );
}
