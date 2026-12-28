import { useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { Alert, Button, Empty, Input, List, Select, Spin, Tag } from 'antd';
import { getIncidentLogs, logDay, type IncidentDetail, type LogWindow } from '../../api/incidents';
import { traceCandidate } from '../../api/observations';
import { toApiError } from '../../api/errors';
import type { ExposureIdentity } from '../../api/exposure';

type Criteria = { range: LogWindow; trace?: string };
export default function IncidentLogs({
  identity,
  incident,
  window,
}: {
  identity: ExposureIdentity;
  incident: IncidentDetail;
  window?: LogWindow;
}) {
  const [duration, setDuration] = useState(window ? 0 : 900000);
  const [filter, setFilter] = useState('');
  const [request, setRequest] = useState<Criteria>();
  const trace = filter.trim();
  const valid = !trace || traceCandidate(trace);
  const range =
    window && !duration
      ? window
      : {
          fromMs: Math.max(0, incident.lastSeenAt - duration),
          toMs: incident.lastSeenAt,
        };
  const query = useQuery({
    queryKey: ['incident-logs', identity, incident.incidentId, incident.version, request],
    enabled: !!request && incident.canReadLogs,
    queryFn: ({ signal }) =>
      getIncidentLogs(identity, incident, request!.range, request!.trace, signal),
    gcTime: 0,
    staleTime: 0,
    retry: false,
    refetchOnReconnect: false,
    refetchOnWindowFocus: false,
  });
  const load = () => {
    if (!valid || !incident.canReadLogs || query.isFetching) return;
    if (request) void query.refetch();
    else setRequest({ range, trace: trace || undefined });
  };
  if (!incident.canReadLogs || toApiError(query.error).status === 403)
    return <span className="action-note">当前无日志读取权限</span>;
  return (
    <section className="command-detail" aria-label="关联日志">
      <h3>关联日志</h3>
      <div className="obs-line">
        <Select
          aria-label="日志时间窗"
          value={duration}
          onChange={(v) => {
            setRequest(undefined);
            setDuration(v);
          }}
          options={[
            ...(window ? [{ label: '沿用事件时窗', value: 0 }] : []),
            { label: '末次信号前 15 分钟', value: 900000 },
            { label: '末次信号前 1 小时', value: 3600000 },
            { label: '末次信号前 24 小时', value: logDay },
          ]}
        />
        <span>
          {new Date(range.fromMs).toLocaleString()} 至 {new Date(range.toMs).toLocaleString()}
        </span>
      </div>
      <Input
        aria-label="日志 traceId"
        aria-invalid={!valid}
        allowClear
        autoComplete="off"
        value={filter}
        placeholder="可选，32 位十六进制 traceId"
        onChange={(e) => {
          setRequest(undefined);
          setFilter(e.target.value);
        }}
        onPressEnter={load}
      />
      {!valid && <span role="alert">请输入非全零的完整 traceId</span>}
      <div className="catalog-links">
        <Button
          disabled={!valid || range.toMs <= range.fromMs}
          loading={query.isFetching}
          onClick={load}
        >
          读取日志
        </Button>
        {request && <Button onClick={() => setRequest(undefined)}>收起日志</Button>}
      </div>
      {request &&
        (query.isPending ? (
          <Spin />
        ) : query.isError ? (
          <Alert showIcon type="warning" message={toApiError(query.error).message} />
        ) : (
          <>
            {query.data.truncated && (
              <Alert showIcon type="info" message="服务端已截断，请缩短时窗或指定 traceId" />
            )}
            {!query.data.items.length ? (
              <Empty description="此范围没有可见日志" />
            ) : (
              <List
                size="small"
                dataSource={query.data.items}
                pagination={{ pageSize: 5, hideOnSinglePage: true, showSizeChanger: false }}
                renderItem={(r) => (
                  <List.Item>
                    <div className="catalog-mobile">
                      <div>
                        <Tag>{r.level}</Tag>
                        {r.service} · {new Date(r.atMs).toLocaleString()}
                      </div>
                      <span>{r.summary}</span>
                      {r.traceId && <span className="mono">{r.traceId}</span>}
                    </div>
                  </List.Item>
                )}
              />
            )}
          </>
        ))}
    </section>
  );
}
