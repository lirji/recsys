import { useEffect, useState, useSyncExternalStore } from 'react';
import {
  Alert,
  Button,
  Card,
  Descriptions,
  Drawer,
  Grid,
  Input,
  Select,
  Space,
  Table,
  Tabs,
  Tag,
  Typography,
} from 'antd';
import { ReloadOutlined, ExportOutlined } from '@ant-design/icons';
import { Link, useLocation, useSearchParams } from 'react-router-dom';
import { useQuery } from '@tanstack/react-query';
import { getSystemHealth, getSystemMetrics } from '../../api/system';
import type { SystemMetrics } from '../../api/types';
import {
  clearObservations,
  grafanaLink,
  observations,
  pauseObservations,
  subscribe,
  traceCandidate,
  type Observation,
} from '../../api/observations';
import PageHeader from '../../components/PageHeader';
import CollapsibleCard from '../../components/CollapsibleCard';
import { features } from '../../config/features';
import { addSample, type Sample } from '../../api/series';
import Experience from '../../components/observability/Experience';
import ServiceHistory from '../../components/observability/ServiceHistory';
import TraceTimeline from '../../components/observability/TraceTimeline';
import MetricTrend from '../../components/observability/MetricTrend';
import { BRAND, LAYOUT } from '../../theme/tokens';

const fields = [
  ['recommendP99Ms', '推荐 P99', 'ms'],
  ['recommendAvgMs', '推荐均值', 'ms'],
  ['recommendQps', '推荐吞吐', 'QPS'],
  ['adP99Ms', '广告 P99', 'ms'],
] as const;
const time = (t?: number) => (t ? new Date(t).toLocaleTimeString() : '—');
const failed = (r: Observation) => !r.status || r.status >= 400;
const value = (m: SystemMetrics | undefined, k: (typeof fields)[number][0]) =>
  m?.available && Number.isFinite(m[k]) ? m[k] : '—';
function External({
  target,
  id,
  label,
}: {
  target: 'online' | 'ads' | 'trace';
  id?: string;
  label: string;
}) {
  const href = grafanaLink(target, id);
  return href ? (
    <a href={href} target="_blank" rel="noopener noreferrer">
      {label} <ExportOutlined />
    </a>
  ) : null;
}

export default function Observability() {
  const compact = Grid.useBreakpoint().md === false;
  const { rows, paused } = useSyncExternalStore(subscribe, observations);
  const from = useLocation().state?.record;
  const [params, setParams] = useSearchParams();
  const tab =
    params.get('tab') === 'experience'
      ? 'experience'
      : features.series && params.get('tab') === 'history'
        ? 'history'
        : 'live';
  const selected = from == null ? undefined : String(from);
  const setSelected = (id?: string) =>
    setParams(params, { replace: true, state: id ? { record: id } : null });
  const current = rows.find((row) => row.id === selected);
  const [needle, setNeedle] = useState('');
  const [result, setResult] = useState('all');
  const [kind, setKind] = useState('');
  const filtered = rows.filter(
    (r) =>
      (!kind || r.name === kind) &&
      (result === 'all' || failed(r) === (result === 'error')) &&
      [r.traceId, r.requestId, r.code, r.name].some((field) =>
        field?.toLowerCase().includes(needle.trim().toLowerCase()),
      ),
  );
  const polling = { enabled: tab === 'live', refetchInterval: 15000, staleTime: 10000 };
  const health = useQuery({ queryKey: ['system-health'], queryFn: getSystemHealth, ...polling });
  const metrics = useQuery({ queryKey: ['system-metrics'], queryFn: getSystemMetrics, ...polling });
  const apps = health.isSuccess ? health.data.filter((x) => x.kind === 'app') : [];
  const issues = apps.filter((x) => x.status !== 'UP');
  const [samples, setSamples] = useState<Sample[]>([]);
  const [measure, setMeasure] = useState<(typeof fields)[number][0]>('recommendP99Ms');
  const sample = metrics.isSuccess ? metrics.data : undefined;
  const failure = metrics.isError ? metrics.errorUpdatedAt : 0;
  useEffect(() => {
    if (tab !== 'live') return;
    if (sample?.checkedAt)
      setSamples((prev) => addSample(prev, { checkedAt: sample.checkedAt, data: sample }));
    else if (failure) setSamples((prev) => addSample(prev, { checkedAt: failure }));
  }, [failure, sample, tab]);
  const previous = samples.find((s) => s.checkedAt < (sample?.checkedAt ?? 0));
  const healthy = apps.length - issues.length;
  return (
    <div className="obs-page">
      <PageHeader
        title="链路观测"
        description="实时页每 15 秒刷新服务指标。浏览器耗时仅代表本标签页的接口往返，包含网络和客户端等待。"
        accent={BRAND}
        extra={
          <Space wrap>
            <Link to="/alerts">告警面板</Link>
            <Link to="/diagnosis">一键诊断</Link>
            {tab === 'live' && (
              <Button
                icon={<ReloadOutlined />}
                loading={health.isFetching || metrics.isFetching}
                onClick={() => {
                  void health.refetch();
                  void metrics.refetch();
                }}
              >
                刷新
              </Button>
            )}
          </Space>
        }
      />
      {features.quality && (
        <div className="obs-line">
          <span>只读查询与体验上报独立。未采样或追踪已过期时无法判断调用原因。</span>
          {sample && tab === 'live' && (
            <span>
              指标观测于 {new Date(sample.checkedAt).toLocaleString()} ·{' '}
              {Date.now() - sample.checkedAt > 30000
                ? '超过两个刷新周期，需复核'
                : '按观测时刻解读'}
            </span>
          )}
        </div>
      )}
      <Tabs
        activeKey={tab}
        onChange={(key) => setParams(key === 'live' ? {} : { tab: key })}
        items={[
          { key: 'live', label: '实时与请求' },
          ...(features.series ? [{ key: 'history', label: '历史与目标' }] : []),
          { key: 'experience', label: '前端体验' },
        ]}
      />
      {tab === 'experience' ? (
        <Experience />
      ) : tab === 'history' ? (
        <ServiceHistory />
      ) : (
        <>
          <section className="obs-panel" aria-label="服务与指标">
            <div className="obs-line">
              <h2>服务健康</h2>
              <Tag
                color={
                  health.isError || issues.length ? 'warning' : apps.length ? 'success' : 'default'
                }
              >
                {health.isError
                  ? '读取失败'
                  : health.isPending
                    ? '检测中'
                    : apps.length
                      ? `${healthy} / ${apps.length} 在线`
                      : '暂无观测'}
              </Tag>
              <span>检查于 {time(Math.max(0, ...apps.map((x) => x.checkedAt)))}</span>
              <External target="online" label="在线看板" />
              <External target="ads" label="广告看板" />
            </div>
            {health.isError ? (
              <Alert showIcon type="warning" message="健康状态未知，请重新刷新。" />
            ) : (
              issues.length > 0 && (
                <div className="obs-line">
                  {issues.map((x) => (
                    <Tag key={x.service} color={x.status === 'DOWN' ? 'error' : 'warning'}>
                      {x.name} · {x.status}
                    </Tag>
                  ))}
                  <Link to="/diagnosis?source=service">检查服务</Link>
                </div>
              )
            )}
            <div className="obs-line">
              <h2>服务端指标</h2>
              <span>
                {metrics.isError
                  ? `读取失败 · 上次读取 ${time(metrics.data?.checkedAt)}`
                  : metrics.isPending
                    ? '读取中'
                    : !sample?.available
                      ? '当前不可用'
                      : `Prometheus · ${time(sample.checkedAt)} · — 表示窗口内无数据`}
              </span>
            </div>
            <div className="obs-grid">
              {fields.map(([k, label, unit]) => (
                <div key={k}>
                  <span>{label}</span>
                  <div>
                    <strong className="mono">{value(sample, k)}</strong> {unit}
                  </div>
                  {previous && sample && <small>上次 {value(previous.data, k)}</small>}
                </div>
              ))}
            </div>
          </section>
          <CollapsibleCard defaultOpen={false} title={`本页采样 · ${samples.length} / 40`}>
            <div className="obs-page">
              <div className="obs-line">
                <Select
                  aria-label="本页趋势指标"
                  value={measure}
                  onChange={setMeasure}
                  options={fields.map(([value, name, unit]) => ({
                    value,
                    label: name + ' · ' + unit,
                  }))}
                />
                <span>缺测与读取失败保留断点，失败时间取浏览器时钟。</span>
              </div>
              {samples.length > 0 && (
                <MetricTrend
                  label={fields.find(([key]) => key === measure)![1]}
                  fromMs={samples[samples.length - 1].checkedAt}
                  toMs={samples[0].checkedAt}
                  gapMs={30000}
                  points={[...samples].reverse().map((s) => {
                    const v = value(s.data, measure);
                    return { atMs: s.checkedAt, value: typeof v === 'number' ? v : null };
                  })}
                />
              )}
              <Table<Sample>
                size="small"
                rowKey="checkedAt"
                scroll={compact ? undefined : { x: 650 }}
                pagination={{ pageSize: 5, hideOnSinglePage: true }}
                dataSource={samples}
                columns={[
                  {
                    title: '检查时间',
                    dataIndex: 'checkedAt',
                    render: (at, row) => time(at) + (row.data ? '' : ' · 读取失败'),
                  },
                  ...fields
                    .filter(([k]) => !compact || k === measure)
                    .map(([k, l, u]) => ({
                      title: l + ' (' + u + ')',
                      key: k,
                      render: (_: unknown, m: Sample) => value(m.data, k),
                    })),
                ]}
              />
            </div>
          </CollapsibleCard>
          <Card
            title="请求记录"
            extra={
              <Space>
                <Button onClick={() => pauseObservations(!paused)}>
                  {paused ? '恢复记录' : '暂停记录'}
                </Button>
                <Button
                  disabled={!rows.length}
                  title="同时清空前端体验样本"
                  onClick={clearObservations}
                >
                  清空
                </Button>
              </Space>
            }
          >
            <div className="obs-page">
              <div className="obs-line">
                <Input
                  aria-label="查找请求"
                  className="obs-filter"
                  allowClear
                  placeholder="接口名、traceId、requestId 或错误码"
                  value={needle}
                  onChange={(e) => setNeedle(e.target.value)}
                />
                <Select
                  aria-label="接口"
                  value={kind}
                  onChange={setKind}
                  options={['', ...new Set([...rows.map((r) => r.name), kind].filter(Boolean))].map(
                    (v) => ({ value: v, label: v || '全部接口' }),
                  )}
                />
                <Select
                  aria-label="HTTP 结果"
                  value={result}
                  onChange={setResult}
                  options={[
                    { value: 'all', label: '全部结果' },
                    { value: 'ok', label: 'HTTP 正常' },
                    { value: 'error', label: '异常' },
                  ]}
                />
                <span>
                  {filtered.length} / {rows.length} 条 · 仅保留最近 100 条
                  {paused ? ' · 已暂停' : ''}
                </span>
              </div>
              <Table<Observation>
                size="small"
                rowKey="id"
                dataSource={filtered}
                scroll={compact ? undefined : { x: 730 }}
                pagination={{ pageSize: 10, showSizeChanger: false, hideOnSinglePage: true }}
                locale={{
                  emptyText: rows.length
                    ? '没有匹配项，请调整筛选'
                    : '尚无请求，请在当前标签页进行调试',
                }}
                columns={
                  compact
                    ? [
                        {
                          title: '请求 · 浏览器耗时',
                          key: 'request',
                          sorter: (a, b) => a.duration - b.duration,
                          render: (_, r) => (
                            <div className="command-detail">
                              <div className="catalog-links">
                                <strong>{r.name}</strong>
                                <span>{time(r.endedAt)}</span>
                                <Button size="small" onClick={() => setSelected(r.id)}>
                                  详情
                                </Button>
                              </div>
                              <div>
                                <Tag color={failed(r) ? 'error' : 'green'}>
                                  {r.status ?? '无响应'}
                                </Tag>
                                {r.duration} ms
                                <div className="mono">
                                  {r.traceId ?? r.requestId ?? r.code ?? '—'}
                                </div>
                              </div>
                            </div>
                          ),
                        },
                      ]
                    : [
                        { title: '结束时间', dataIndex: 'endedAt', render: time, width: 120 },
                        { title: '接口', dataIndex: 'name', width: 110 },
                        {
                          title: 'HTTP',
                          key: 'status',
                          width: 96,
                          render: (_, r) => (
                            <Tag color={failed(r) ? 'error' : 'green'}>{r.status ?? '无响应'}</Tag>
                          ),
                        },
                        {
                          title: '浏览器耗时',
                          dataIndex: 'duration',
                          width: 130,
                          sorter: (a, b) => a.duration - b.duration,
                          render: (n) => n + ' ms',
                        },
                        {
                          title: '标识 / 错误码',
                          key: 'trace',
                          ellipsis: true,
                          render: (_, r) => (
                            <span className="mono">
                              {r.traceId ?? r.requestId ?? r.code ?? '—'}
                            </span>
                          ),
                        },
                        {
                          title: '操作',
                          key: 'action',
                          fixed: 'right',
                          width: 80,
                          render: (_, r) => (
                            <Button type="link" size="small" onClick={() => setSelected(r.id)}>
                              详情
                            </Button>
                          ),
                        },
                      ]
                }
              />
            </div>
          </Card>
        </>
      )}
      <Drawer
        destroyOnHidden
        width={
          features.traces && traceCandidate(current?.traceId)
            ? 'min(100%, var(--editor-width))'
            : LAYOUT.drawer
        }
        title="请求详情"
        open={selected != null}
        onClose={() => setSelected(undefined)}
      >
        {selected &&
          (current ? (
            <div className="obs-page command-detail" key={current.id}>
              <Descriptions column={1} layout="vertical" size="small">
                <Descriptions.Item label="接口">
                  {current.name} · {time(current.endedAt)}
                </Descriptions.Item>
                <Descriptions.Item label="浏览器耗时">{current.duration} ms</Descriptions.Item>
                <Descriptions.Item label="HTTP 结果">
                  {current.status ?? '无响应'} {current.code}
                </Descriptions.Item>
                {(['traceId', 'requestId'] as const).map((k) => (
                  <Descriptions.Item key={k} label={k}>
                    {current[k] ? (
                      <Typography.Text className="mono" copyable>
                        {current[k]}
                      </Typography.Text>
                    ) : (
                      '未返回'
                    )}
                  </Descriptions.Item>
                ))}
              </Descriptions>
              <Alert
                type="info"
                showIcon
                message={
                  traceCandidate(current.traceId)
                    ? features.traces
                      ? '可按此标识查询调用树'
                      : '可尝试在 Tempo 查询'
                    : '无可查询的分布式追踪标识'
                }
                description={
                  traceCandidate(current.traceId)
                    ? features.traces
                      ? '未采样、未导出或已过期时可能查不到。'
                      : '在 Grafana Explore 选择 Tempo 并粘贴 traceId。未采样、未导出或已过期时可能查不到。'
                    : '短标识仅供本地排查。requestId 用于业务归因。'
                }
              />
              {features.traces && traceCandidate(current.traceId) ? (
                <TraceTimeline id={current.traceId!} />
              ) : (
                <External target="trace" id={current.traceId} label="在 Grafana 查询" />
              )}
              <Link to="/diagnosis">检查当前系统</Link>
            </div>
          ) : (
            <Alert type="info" message="该记录已清空或过期" />
          ))}
      </Drawer>
    </div>
  );
}
