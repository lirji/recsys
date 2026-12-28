import { useEffect, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { Link, useSearchParams } from 'react-router-dom';
import { Alert, Button, Select, Spin, Table, Tag } from 'antd';
import { toApiError } from '../../api/errors';
import type { ExposureIdentity } from '../../api/exposure';
import {
  getSeries,
  services,
  metrics,
  windows,
  type MetricQuery,
  type Point,
} from '../../api/series';
import { features } from '../../config/features';
import ScopedPanel from '../ScopedPanel';
import MetricTrend from './MetricTrend';

function pick<T extends object>(options: T, value: string | null, fallback: keyof T) {
  return value && Object.prototype.hasOwnProperty.call(options, value)
    ? (value as keyof T)
    : fallback;
}
const labels = { '15m': '15 分钟', '1h': '1 小时', '24h': '24 小时' } as const;
const options = (items: Record<string, string>) =>
  Object.entries(items).map(([value, label]) => ({ label, value }));
const pct = (n: number) => Number((n * 100).toFixed(3)) + '%';
const now = () => Math.floor(Date.now() / 1000) * 1000;
const time = (t: number) => new Date(t).toLocaleString();

export default function ServiceHistory() {
  return <ScopedPanel>{(identity) => <History identity={identity} />}</ScopedPanel>;
}

function History({ identity }: { identity: ExposureIdentity }) {
  const [params, setParams] = useSearchParams();
  const service = pick(services, params.get('service'), 'recommendation');
  const metric = pick(metrics, params.get('metric'), 'p99');
  const duration = pick(windows, params.get('range'), '15m');
  const [openedAt] = useState(now);
  const [lastSuccess, setLastSuccess] = useState<number>();
  const end = Number(params.get('end'));
  const toMs =
    Number.isSafeInteger(end) && end >= windows[duration] && end <= now() ? end : openedAt;
  const fromMs = toMs - windows[duration];
  const query: MetricQuery = { service, metric, fromMs, toMs };
  const result = useQuery({
    queryKey: ['service-series', identity, query],
    queryFn: ({ signal }) => getSeries(query, identity, signal),
    retry: false,
    gcTime: 0,
    staleTime: 0,
    refetchOnReconnect: false,
  });
  useEffect(() => {
    if (result.isSuccess) setLastSuccess(result.dataUpdatedAt);
  }, [result.isSuccess, result.dataUpdatedAt]);
  const set = (next: Record<string, string>) => {
    setParams(
      { tab: 'history', service, metric, range: duration, end: String(toMs), ...next },
      { replace: true },
    );
  };
  // 只保存非敏感窗口与选点，使离开告警页后浏览器返回仍可复现同一窗口。
  useEffect(() => {
    if (end !== toMs) {
      const next = new URLSearchParams(params);
      next.set('end', String(toMs));
      setParams(next, { replace: true });
    }
  }, [end, params, setParams, toMs]);
  const data = result.isSuccess ? result.data : undefined;
  const selected = data?.points.find((p) => String(p.atMs) === params.get('atMs'));
  const format = (n: number) =>
    data?.unit === 'ratio' ? pct(n) : Number(n.toFixed(3)) + ' ' + data?.unit;
  const [pageOverride, setPageOverride] = useState<{ key: string; page: number }>();
  const pageKey = params.toString();
  const selectedPage = data && selected ? Math.floor(data.points.indexOf(selected) / 10) + 1 : 1;
  const focus = (atMs: number) => {
    setPageOverride(undefined);
    set({ atMs: String(atMs) });
  };
  const alertParams = new URLSearchParams({
    source: metric === 'p99' || metric === 'p95' ? 'latency' : 'service',
    fromMs: String(fromMs),
    toMs: String(toMs),
  });
  if (features.incidents) alertParams.set('tab', 'incidents');
  if (selected) alertParams.set('atMs', String(selected.atMs));
  const info = toApiError(result.error);
  return (
    <section className="obs-panel" aria-label="历史指标">
      <div className="obs-line">
        <h2>历史指标</h2>
        <Select
          aria-label="指标服务"
          value={service}
          options={options(services)}
          onChange={(v) => set({ service: v })}
        />
        <Select
          aria-label="指标类型"
          value={metric}
          options={options(metrics)}
          onChange={(v) => set({ metric: v })}
        />
        <Select
          aria-label="历史窗口"
          value={duration}
          options={options(labels)}
          onChange={(v) => set({ range: v })}
        />
        <Button loading={result.isFetching} onClick={() => void result.refetch()}>
          重读当前窗口
        </Button>
      </div>
      <div className="obs-line">
        <span>
          {time(fromMs)} 至 {time(toMs)} · 本地时间，结束时刻已固定
        </span>
        <Button size="small" onClick={() => set({ end: String(now()) })}>
          更新到现在
        </Button>
      </div>
      {result.isPending && <Spin />}
      {result.isError && (
        <Alert
          showIcon
          type="warning"
          message={info.message}
          description={
            lastSuccess && info.status !== 403 && info.status !== 401
              ? `本页上次成功读取于 ${time(lastSuccess)}，当前窗口无可展示结果。`
              : undefined
          }
        />
      )}
      {data && (
        <>
          <div className="obs-line">
            <span>
              来源 {data.source} · 步长 {data.stepSec} 秒
            </span>
            <Tag color={data.coverage === 1 ? 'success' : 'warning'}>
              覆盖率 {data.coverage === null ? '未知' : pct(data.coverage)}
            </Tag>
            <span>
              缺测 {data.missing} / {data.points.length} 个时点
            </span>
            {!!data.conflicts && <span>同一时点的冲突值按缺测处理</span>}
          </div>
          <MetricTrend
            label={metrics[metric]}
            fromMs={fromMs}
            toMs={toMs}
            points={data.points}
            gapMs={data.stepSec * 1000}
            releases={data.releases}
            format={format}
            selected={selected?.atMs}
            onSelect={focus}
          />
          <div className="obs-line">
            <span>{data.releases.length ? '虚线表示发布' : '此窗口无发布记录'}</span>
            {data.releases.map((r, i) => (
              <Tag key={i}>
                {time(r.atMs)} · {r.version}
              </Tag>
            ))}
          </div>
          <div className="obs-line">
            <h2>服务目标</h2>
            {data.slo ? (
              <span>
                {time(data.slo.fromMs)} 至 {time(data.slo.toMs)} · 目标 {pct(data.slo.target)}
              </span>
            ) : (
              <span>未配置目标</span>
            )}
          </div>
          {data.slo && (
            <div className="obs-grid">
              <div>
                有效请求
                <br />
                <strong>{data.slo.eligible}</strong>
              </div>
              <div>
                达标请求
                <br />
                <strong>{data.slo.good}</strong>
              </div>
              <div>
                实际达标率
                <br />
                <strong>
                  {data.slo.eligible ? pct(data.slo.good / data.slo.eligible) : '未知'}
                </strong>
              </div>
              <div>
                错误预算消耗
                <br />
                <strong>{data.slo.consumed === null ? '不适用' : pct(data.slo.consumed)}</strong>
                {data.slo.over && <Tag color="error">超支</Tag>}
              </div>
            </div>
          )}
          <div className="catalog-links">
            <strong>时点明细</strong>
            {selected && (
              <Link to={'/alerts?' + alertParams.toString()}>
                {features.incidents ? '查看同一窗口的事件' : '查看当前告警'}
              </Link>
            )}
          </div>
          <Table<Point>
            size="small"
            rowKey="atMs"
            dataSource={data.points}
            pagination={{
              pageSize: 10,
              showSizeChanger: false,
              hideOnSinglePage: true,
              current: pageOverride?.key === pageKey ? pageOverride.page : selectedPage,
              onChange: (page) => setPageOverride({ key: pageKey, page }),
            }}
            columns={[
              {
                title: '本地时间',
                dataIndex: 'atMs',
                render: (t: number) => (
                  <span>
                    {new Date(t).toLocaleDateString()}{' '}
                    <span style={{ whiteSpace: 'nowrap' }}>{new Date(t).toLocaleTimeString()}</span>
                  </span>
                ),
              },
              {
                title: metrics[metric],
                dataIndex: 'value',
                render: (v) => (v == null ? '缺测' : format(v)),
              },
              {
                title: '定位',
                key: 'focus',
                width: 94,
                render: (_, r) => (
                  <Button
                    size="small"
                    aria-pressed={r === selected}
                    aria-label={'选中 ' + time(r.atMs)}
                    onClick={() => focus(r.atMs)}
                  >
                    {r === selected ? '已选中' : '选中'}
                  </Button>
                ),
              },
            ]}
          />
        </>
      )}
    </section>
  );
}
