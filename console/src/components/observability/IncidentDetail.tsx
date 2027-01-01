import { Link } from 'react-router-dom';
import { useEffect, useRef, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { Alert, Button, Select, Spin, Tag, Timeline } from 'antd';
import type { ExposureIdentity } from '../../api/exposure';
import { features } from '../../config/features';
import { sourceNames } from '../../api/alerts';
import { toApiError } from '../../api/errors';
import {
  acceptsAction,
  actionNames,
  getIncident,
  sameIntent,
  stateNames,
  type Incident,
  type IncidentAction,
  type IncidentDetail as Detail,
  type LogWindow,
} from '../../api/incidents';
import {
  isOutstanding,
  submitVersionCommand,
  type VersionReceipt,
} from '../../api/versionCommands';
import { exposureEpoch } from '../../exposure/identity';
import { useCommandRecovery, useVersionReceipt } from '../../hooks/useVersionReceipt';
import CommandReceipt from '../CommandReceipt';
import IncidentLogs from './IncidentLogs';

type Proposal = { detail: Detail; action: IncidentAction; assigneeId?: string };
const time = (t: number) => new Date(t).toLocaleString();
export default function IncidentDetail({
  identity,
  selected,
  range,
  onChange,
}: {
  identity: ExposureIdentity;
  selected: Incident;
  range?: LogWindow;
  onChange: () => void;
}) {
  const resource = { kind: 'incident', id: selected.incidentId } as const;
  const recent = useVersionReceipt(resource);
  const query = useQuery({
    queryKey: ['incident', identity, selected.incidentId],
    queryFn: ({ signal }) => getIncident(identity, selected, signal),
    retry: false,
    staleTime: 0,
    gcTime: 0,
    refetchOnWindowFocus: false,
    refetchOnReconnect: false,
  });
  const [target, setTarget] = useState<string>();
  const [proposal, setProposal] = useState<Proposal>();
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState('');
  const [denied, setDenied] = useState(false);
  const lock = useRef(false);
  const mounted = useRef(false);
  const review = useRef<HTMLHeadingElement>(null);
  useEffect(() => {
    mounted.current = true;
    return () => {
      mounted.current = false;
    };
  }, []);
  const active = () => mounted.current && identity.epoch === exposureEpoch();
  const data = query.isSuccess && !denied ? query.data : undefined;
  const recovery = useCommandRecovery(identity, resource);
  const pending = isOutstanding(recent);
  const stale = recent?.state === 'COMPLETED' && data?.version === recent.expectedVersion;
  const locked = !recovery.ready || pending || busy || query.isFetching || stale;
  const refresh = async (result?: VersionReceipt) => {
    setProposal(undefined);
    setTarget(undefined);
    setNotice('');
    const next = await query.refetch();
    if (!active()) return;
    if (next.isSuccess && result?.state === 'COMPLETED' && result.version !== next.data.version)
      setNotice('命令完成版本与当前读取不同，请核对最新处理人和时间线。');
    onChange();
  };
  const start = (action: IncidentAction) => {
    const assigneeId = action === 'TRANSFER' ? target : undefined;
    if (!data || locked || !acceptsAction(data, action, assigneeId)) return;
    setNotice('');
    setProposal({ detail: data, action, assigneeId });
  };
  const confirm = async () => {
    if (!features.incidentActions || lock.current || locked || !proposal || !data) return;
    const { action, assigneeId, detail } = proposal;
    lock.current = true;
    review.current?.focus();
    setBusy(true);
    setProposal(undefined);
    setNotice('');
    try {
      // 确认后重读当前版本及服务端授权。抽屉关闭时不再从读取推进到写入。
      const fresh = await query.refetch();
      if (!active() || !fresh.isSuccess) return;
      if (!sameIntent(detail, fresh.data, action, assigneeId)) {
        setTarget(undefined);
        setNotice('事件版本、处理人或可选操作已变化，本次未提交。请重新核对。');
        onChange();
        return;
      }
      const receipt = await submitVersionCommand(identity, resource, {
        expectedVersion: detail.version,
        action,
        ...(assigneeId ? { assigneeId } : {}),
      });
      if (!active()) return;
      setTarget(undefined);
      if (!isOutstanding(receipt)) await refresh(receipt);
    } catch (error) {
      if (!active()) return;
      const info = toApiError(error);
      if (info.status === 401 || info.status === 403) setDenied(true);
      else setNotice(info.message);
    } finally {
      lock.current = false;
      if (active()) setBusy(false);
    }
  };
  const { status: queryStatus, message: publicMessage } = toApiError(query.error);
  if (denied || queryStatus === 403 || queryStatus === 401)
    return <Alert type="warning" showIcon message="当前无权查看此事件，请关闭详情并刷新事件列表" />;
  return (
    <div className="command-detail">
      {recovery.failed && (
        <Alert type="warning" message="无法恢复本标签未决号，暂停新操作，请按原号核对" />
      )}
      <div className="catalog-links">
        <strong className="mono">{selected.incidentId}</strong>
        <Button loading={query.isFetching} disabled={busy} onClick={() => void refresh()}>
          刷新详情
        </Button>
      </div>
      {query.isError ? (
        <Alert type="warning" showIcon message={publicMessage} />
      ) : query.isPending ? (
        <Spin />
      ) : null}
      {data && (
        <>
          <div className="catalog-links">
            <Tag color={data.severity === 'ERROR' ? 'error' : 'default'}>{data.severity}</Tag>
            <strong>
              {stateNames[data.state]} · {sourceNames[data.source]}
            </strong>
            <span>版本 {data.version}</span>
            <span>处理人 {data.assigneeLabel ?? '未分配'}</span>
          </div>
          <span>{data.summary}</span>
          {features.quality && (
            <div className="obs-line">
              <span>影响线索 · {sourceNames[data.source]}，时窗重叠不能证明因果</span>
              {features.series && (
                <Link
                  to={
                    '/observability?tab=history&range=15m&end=' +
                    Math.floor(data.lastSeenAt / 1000) * 1000
                  }
                >
                  末次信号前 15 分钟
                </Link>
              )}
              <Link to={'/diagnosis?source=' + data.source + '&observed=' + data.lastSeenAt}>
                复核当前诊断
              </Link>
              {data.source === 'data-quality' && <Link to="/data-quality">查看质量历史</Link>}
            </div>
          )}
          <div className="action-note">
            首次 {time(data.openedAt)} · 末次信号 {time(data.lastSeenAt)}
          </div>
        </>
      )}
      {notice && <Alert type="warning" showIcon message={notice} />}
      {stale && <Alert type="warning" showIcon message="已完成的处置还未在详情体现，请刷新详情" />}
      <section className="command-detail">
        <h3 ref={review} tabIndex={-1}>
          处置与核对
        </h3>
        <CommandReceipt
          key={recent?.id ?? 'manual'}
          identity={identity}
          resource={resource}
          onRestricted={() => setDenied(true)}
          onChecked={(record, own) => {
            if (own && !isOutstanding(record)) void refresh(record);
          }}
        />
        {data &&
          (data.state === 'RESOLVED' ? (
            <span>事件已恢复，保留处置历史。</span>
          ) : !features.incidentActions || !data.allowedActions.length ? (
            <span>当前仅可查看和核对命令。</span>
          ) : proposal ? (
            <div className="command-detail">
              <Alert
                showIcon
                type="warning"
                message={'确认' + actionNames[proposal.action] + '？'}
                description={
                  <div className="action-note">
                    <span>
                      {data.incidentId} · 当前版本 {data.version} · 处理人{' '}
                      {data.assigneeLabel ?? '未分配'}
                    </span>
                    {proposal.assigneeId && (
                      <span>
                        移交给 {data.assignees.find((p) => p.id === proposal.assigneeId)?.label} ·{' '}
                        {proposal.assigneeId}
                      </span>
                    )}
                    {proposal.action === 'RESOLVE' && (
                      <span>请先核实实际服务状态。标记恢复后本次事件不可再处置。</span>
                    )}
                  </div>
                }
              />
              <div className="catalog-links">
                <Button
                  autoFocus
                  onClick={() => {
                    review.current?.focus();
                    setProposal(undefined);
                  }}
                >
                  取消
                </Button>
                <Button
                  type="primary"
                  danger={proposal.action === 'RESOLVE'}
                  disabled={locked}
                  onClick={confirm}
                >
                  确认{actionNames[proposal.action]}
                </Button>
              </div>
            </div>
          ) : (
            <div className="command-detail">
              {data.allowedActions.includes('TRANSFER') && (
                <div className="obs-line">
                  <Select
                    aria-label="移交对象"
                    className="experience-filter"
                    placeholder="选择移交对象"
                    allowClear
                    disabled={locked || !data.assignees.length}
                    value={target}
                    onChange={setTarget}
                    options={data.assignees.map((p) => ({
                      label: p.label + ' · ' + p.id,
                      value: p.id,
                    }))}
                  />
                  {!data.assignees.length && <span>当前无可移交对象</span>}
                </div>
              )}
              <div className="catalog-links">
                {data.allowedActions.map((action) => (
                  <Button
                    key={action}
                    disabled={
                      locked ||
                      !acceptsAction(data, action, action === 'TRANSFER' ? target : undefined)
                    }
                    onClick={() => start(action)}
                  >
                    {actionNames[action]}
                  </Button>
                ))}
              </div>
            </div>
          ))}
      </section>
      {data && (
        <>
          <section className="command-detail">
            <h3>事件时间线</h3>
            {data.timeline.length ? (
              <Timeline
                items={data.timeline.map((entry) => ({
                  children: (
                    <div className="action-note">
                      <strong>
                        {entry.action === 'OPEN' ? '创建事件' : actionNames[entry.action]} ·{' '}
                        {entry.actorLabel}
                      </strong>
                      <time dateTime={new Date(entry.atMs).toISOString()}>{time(entry.atMs)}</time>
                    </div>
                  ),
                }))}
              />
            ) : (
              <span>暂无处置记录</span>
            )}
          </section>
          {!query.isFetching && (
            <IncidentLogs key={data.version} identity={identity} incident={data} window={range} />
          )}
        </>
      )}
    </div>
  );
}
