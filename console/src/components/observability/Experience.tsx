import { useMemo, useState, useSyncExternalStore } from 'react';
import { Alert, Button, Grid, Select, Spin, Table, Tag } from 'antd';
import { useQuery } from '@tanstack/react-query';
import {
  clearObservations,
  observations,
  pauseObservations,
  subscribe,
} from '../../api/observations';
import {
  bucketNames,
  experienceSnapshot,
  localLimit,
  metricNames,
  resultNames,
  subscribeExperience,
} from '../../api/experience';
import {
  aggregate,
  experienceKey,
  getExperienceSummary,
  type ExperienceRow,
} from '../../api/experienceSummary';
import type { ExposureIdentity } from '../../api/exposure';
import { toApiError } from '../../api/errors';
import { features } from '../../config/features';
import { windows } from '../../api/series';
import ScopedPanel from '../ScopedPanel';

const vitalsStatus = {
  off: '未启用文档指标',
  waiting: '等待加载',
  observing: '正在观测文档',
  ended: '本次文档观测已结束',
  unavailable: '本次文档未采集',
};
const transferStatus = {
  off: '未启用上传',
  excluded: '未进入抽样',
  ready: '隐藏页面时尝试发送',
  sending: '正在发送',
  received: '上次批次已接收',
  discarded: '上次批次已丢弃',
  denied: '未获授权，已停止上传',
};
const metricLabel = (metric: ExperienceRow['metric']) =>
  metricNames[metric] + (['LCP', 'INP', 'CLS'].includes(metric) ? ' · ' + metric : '');
const device = (d: ExperienceRow['deviceClass']) => (d === 'mobile' ? '窄屏' : '宽屏');
const choices = (values: string[], all: string) => [
  { value: '', label: all },
  ...[...new Set(values)].map((value) => ({ value, label: value })),
];
const sum = (rows: ExperienceRow[]) => rows.reduce((total, row) => total + row.count, 0);

function Distribution({ rows, source }: { rows: ExperienceRow[]; source: string }) {
  const compact = Grid.useBreakpoint().lg === false;
  const [route, setRoute] = useState('');
  const [build, setBuild] = useState('');
  const [metric, setMetric] = useState('');
  const filtered = rows.filter(
    (r) =>
      (!route || route === r.routeTemplate) &&
      (!build || build === r.build) &&
      (!metric || r.metric === metric),
  );
  const http = filtered.filter((r) => r.metric === 'http');
  const count = sum(http);
  const errors = sum(http.filter((r) => r.resultClass !== 'ok'));
  const render = sum(filtered.filter((r) => r.metric === 'renderError'));
  return (
    <div className="obs-page">
      <div className="obs-line">
        <Select
          className="experience-filter"
          aria-label={source + '路由'}
          value={route}
          options={choices(
            rows.map((r) => r.routeTemplate),
            '全部路由',
          )}
          onChange={setRoute}
        />
        <Select
          className="experience-filter"
          aria-label={source + '构建'}
          value={build}
          options={choices(
            rows.map((r) => r.build),
            '全部构建',
          )}
          onChange={setBuild}
        />
        <Select
          aria-label={source + '指标'}
          value={metric}
          options={[
            { value: '', label: '全部指标' },
            ...Object.keys(metricNames).map((value) => ({
              value,
              label: metricLabel(value as ExperienceRow['metric']),
            })),
          ]}
          onChange={setMetric}
        />
        <Button
          disabled={!route && !metric && !build}
          onClick={() => {
            setRoute('');
            setBuild('');
            setMetric('');
          }}
        >
          清除筛选
        </Button>
      </div>
      <div className="obs-grid">
        <div>
          筛选后样本
          <br />
          <strong>{sum(filtered) || '—'}</strong>
        </div>
        <div>
          接口往返
          <br />
          <strong>{count || '—'}</strong>
        </div>
        <div>
          接口失败
          <br />
          <strong>{count ? errors + ' / ' + count : '—'}</strong>
        </div>
        <div>
          渲染错误
          <br />
          <strong>{render || '—'}</strong>
        </div>
      </div>
      <Table<ExperienceRow>
        size="small"
        rowKey={experienceKey}
        dataSource={filtered}
        pagination={{ pageSize: 10, hideOnSinglePage: true, showSizeChanger: false }}
        locale={{ emptyText: rows.length ? '当前筛选没有样本' : '暂未收到样本' }}
        columns={
          compact
            ? [
                {
                  key: 'summary',
                  title: '路由与样本分布',
                  sorter: (a, b) => a.count - b.count,
                  render: (_, r) => (
                    <div className="catalog-mobile">
                      <strong>{r.routeTemplate}</strong>
                      <span>
                        {metricLabel(r.metric)} · {bucketNames[r.valueBucket]} · {r.count} 条
                      </span>
                      <span className="mono">
                        {r.build} · {device(r.deviceClass)} · {resultNames[r.resultClass]}
                      </span>
                    </div>
                  ),
                },
              ]
            : [
                {
                  title: '路由与构建',
                  key: 'source',
                  render: (_, r) => (
                    <div className="catalog-mobile">
                      <strong>{r.routeTemplate}</strong>
                      <span className="mono">
                        {r.build} · {device(r.deviceClass)}
                      </span>
                    </div>
                  ),
                },
                { title: '指标', key: 'metric', render: (_, r) => metricLabel(r.metric) },
                { title: '区间', key: 'bucket', render: (_, r) => bucketNames[r.valueBucket] },
                { title: '结果', key: 'result', render: (_, r) => resultNames[r.resultClass] },
                { title: '样本', dataIndex: 'count', sorter: (a, b) => a.count - b.count },
              ]
        }
      />
    </div>
  );
}

function Remote({ identity }: { identity: ExposureIdentity }) {
  const [range, setRange] = useState<keyof typeof windows>('1h');
  const query = useQuery({
    queryKey: ['experience', identity, range],
    queryFn: ({ signal }) => getExperienceSummary(range, identity, signal),
    retry: false,
    gcTime: 0,
    staleTime: 0,
    refetchOnReconnect: false,
  });
  return (
    <section className="obs-panel" aria-label="服务端聚合">
      <div className="obs-line">
        <h2>服务端聚合</h2>
        <Select
          aria-label="聚合窗口"
          value={range}
          onChange={setRange}
          options={[
            { value: '15m', label: '15 分钟' },
            { value: '1h', label: '1 小时' },
            { value: '24h', label: '24 小时' },
          ]}
        />
        <Button loading={query.isFetching} onClick={() => void query.refetch()}>
          重读聚合
        </Button>
      </div>
      {query.isPending ? (
        <Spin />
      ) : query.isError ? (
        <Alert showIcon type="warning" message={toApiError(query.error).message} />
      ) : (
        <>
          <div className="action-note">
            {new Date(query.data.fromMs).toLocaleString()} 至{' '}
            {new Date(query.data.toMs).toLocaleString()} · 按接收时间统计，样本数不代表人数。
          </div>
          <Distribution key={range} rows={query.data.rows} source="聚合" />
        </>
      )}
    </section>
  );
}

export default function Experience() {
  const { paused, rows } = useSyncExternalStore(subscribe, observations);
  const { samples, vitals, transfer } = useSyncExternalStore(
    subscribeExperience,
    experienceSnapshot,
  );
  const groups = useMemo(() => aggregate(samples), [samples]);
  return (
    <>
      <section className="obs-panel" aria-label="本地体验">
        <div className="obs-line">
          <h2>当前标签页</h2>
          <Tag>{paused ? '已暂停' : transferStatus[transfer]}</Tag>
          <span>{vitalsStatus[vitals]}</span>
          <span>
            {samples.length} / {localLimit} 条
          </span>
          <Button onClick={() => pauseObservations(!paused)}>
            {paused ? '恢复记录' : '暂停记录'}
          </Button>
          <Button
            disabled={!rows.length && !samples.length && transfer !== 'sending'}
            onClick={clearObservations}
          >
            清空请求与体验
          </Button>
        </div>
        <div className="action-note">
          <span>
            站内切换从路径变更到页面挂载，首个业务读取计至首条白名单请求完成。接口往返按请求发起页统计。
          </span>
          <span>
            文档指标归入首次加载的页面。此页不计入样本。暂停与清空同时作用于请求记录，已结束的文档观测需重新加载。
          </span>
          {features.experienceSend && (
            <span>
              抽样概率 {features.sampleRate * 100}% ·
              仅发送构建、路由模板、指标区间、结果分类、屏幕类别与采样率。
            </span>
          )}
        </div>
        <Distribution rows={groups} source="本地" />
      </section>
      {features.experienceRead && (
        <ScopedPanel>{(identity) => <Remote identity={identity} />}</ScopedPanel>
      )}
    </>
  );
}
