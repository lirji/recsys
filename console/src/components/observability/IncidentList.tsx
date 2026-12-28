import { useEffect, useState } from 'react';
import { Alert, Button, Drawer, Empty, Grid, Select, Spin, Table, Tag } from 'antd';
import { useQuery } from '@tanstack/react-query';
import { useSearchParams } from 'react-router-dom';
import { alertSources, sourceNames } from '../../api/alerts';
import {
  getIncidents,
  incidentSearch,
  incidentStates,
  stateNames,
  type Incident,
} from '../../api/incidents';
import { toApiError } from '../../api/errors';
import type { ExposureIdentity } from '../../api/exposure';
import ScopedPanel from '../ScopedPanel';
import CursorButtons from '../CursorButtons';
import IncidentDetail from './IncidentDetail';

const time = (t: number) => new Date(t).toLocaleString();
export default function IncidentList() {
  const [params, setParams] = useSearchParams();
  const values = incidentSearch(params);
  const change = (key: string, value: string) => {
    const next = new URLSearchParams(params);
    if (value) next.set(key, value);
    else next.delete(key);
    setParams(next, { replace: true });
  };
  const allTime = () => {
    const next = new URLSearchParams(params);
    for (const key of ['fromMs', 'toMs', 'atMs']) next.delete(key);
    setParams(next, { replace: true });
  };
  const { filter, invalid, window, atMs } = values;
  return (
    <section className="obs-panel" aria-label="事件列表">
      <div className="obs-line">
        <Select
          aria-label="事件来源"
          value={filter.source ?? ''}
          onChange={(v) => change('source', v)}
          options={[
            { label: '全部来源', value: '' },
            ...alertSources.map((value) => ({ label: sourceNames[value], value })),
          ]}
        />
        <Select
          aria-label="事件状态"
          value={filter.state ?? ''}
          onChange={(v) => change('state', v)}
          options={[
            { label: '全部状态', value: '' },
            ...incidentStates.map((value) => ({ label: stateNames[value], value })),
          ]}
        />
        <Button onClick={() => setParams({ tab: 'incidents' }, { replace: true })}>清除筛选</Button>
      </div>
      {invalid ? (
        <Alert type="warning" showIcon message="筛选条件无效，请清除筛选后重新查询" />
      ) : (
        <>
          {window && (
            <div className="obs-line">
              <span>
                相交时间窗 {time(window.fromMs)} 至 {time(window.toMs)}
              </span>
              {atMs !== undefined && <span>定位时点 {time(atMs)}</span>}
              <Button onClick={allTime}>移除时窗</Button>
            </div>
          )}
          <ScopedPanel>
            {(identity) => (
              <IncidentPage key={params.toString()} identity={identity} values={values} />
            )}
          </ScopedPanel>
        </>
      )}
    </section>
  );
}
function IncidentPage({
  identity,
  values,
}: {
  identity: ExposureIdentity;
  values: ReturnType<typeof incidentSearch>;
}) {
  const compact = Grid.useBreakpoint().md === false;
  const [stack, setStack] = useState<string[]>([]);
  const [selected, setSelected] = useState<Incident>();
  const after = stack[stack.length - 1];
  const query = useQuery({
    queryKey: ['incidents', identity, values.filter, after],
    queryFn: ({ signal }) => getIncidents(identity, values.filter, after, signal),
    gcTime: 0,
    staleTime: 0,
    retry: false,
    refetchOnReconnect: false,
  });
  useEffect(() => {
    if (query.isError) setSelected(undefined);
  }, [query.isError]);
  const refresh = () => void query.refetch();
  const detail = (row: Incident) => (
    <Button size="small" aria-label={'查看事件 ' + row.incidentId} onClick={() => setSelected(row)}>
      查看事件
    </Button>
  );
  const summary = (row: Incident) => (
    <div className="catalog-mobile">
      <strong>{row.incidentId}</strong>
      <div>
        <Tag
          color={row.severity === 'ERROR' ? 'error' : row.severity === 'WARN' ? 'warning' : 'blue'}
        >
          {row.severity}
        </Tag>
        {sourceNames[row.source]}
      </div>
    </div>
  );
  const status = (row: Incident) => (
    <span>
      {stateNames[row.state]} · {row.assigneeLabel ?? '未分配'}
    </span>
  );
  const interval = (row: Incident) => (
    <div className="action-note">
      <span>首次 {time(row.openedAt)}</span>
      <span>末次 {time(row.lastSeenAt)}</span>
    </div>
  );
  return (
    <div className="obs-page">
      <div className="obs-line">
        <Button loading={query.isFetching} onClick={refresh}>
          刷新事件
        </Button>
        {query.isSuccess && (
          <span>
            本批 {query.data.items.length} 条 · 读取于 {time(query.dataUpdatedAt)}
          </span>
        )}
      </div>
      {query.isError ? (
        <Alert
          showIcon
          type="warning"
          message={toApiError(query.error).message}
          action={after ? <Button onClick={() => setStack([])}>重读首批</Button> : undefined}
        />
      ) : query.isPending ? (
        <Spin />
      ) : (
        <>
          {query.data.items.length ? (
            <Table<Incident>
              size="small"
              rowKey="incidentId"
              pagination={false}
              dataSource={query.data.items}
              columns={
                compact
                  ? [
                      {
                        key: 'event',
                        title: '事件与处理状态',
                        render: (_, row) => (
                          <div className="command-detail">
                            {summary(row)}
                            {status(row)}
                            {interval(row)}
                            {detail(row)}
                          </div>
                        ),
                      },
                    ]
                  : [
                      { title: '事件与来源', key: 'source', render: (_, r) => summary(r) },
                      { title: '状态与处理人', key: 'state', render: (_, r) => status(r) },
                      { title: '信号时刻', key: 'time', render: (_, r) => interval(r) },
                      { title: '操作', key: 'open', width: 104, render: (_, r) => detail(r) },
                    ]
              }
            />
          ) : (
            <Empty description="当前范围没有事件" />
          )}
          <CursorButtons
            label="事件"
            stack={stack}
            next={query.data.nextCursor}
            onChange={setStack}
          />
        </>
      )}
      <Drawer
        title="事件详情"
        open={!!selected && !query.isError}
        destroyOnHidden
        width="min(100%, var(--editor-width))"
        onClose={() => setSelected(undefined)}
      >
        {selected && !query.isError && (
          <IncidentDetail
            key={selected.incidentId}
            identity={identity}
            selected={selected}
            range={values.window}
            onChange={refresh}
          />
        )}
      </Drawer>
    </div>
  );
}
