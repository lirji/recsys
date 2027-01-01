import { useEffect, useState, type ReactNode } from 'react';
import { Alert, Button, Empty, Input, Select, Spin, Tabs, Tag, Typography } from 'antd';
import { useQuery } from '@tanstack/react-query';
import { Link, useLocation } from 'react-router-dom';
import { validCommandId } from '../../api/contract';
import type { ExposureIdentity } from '../../api/exposure';
import { toApiError } from '../../api/errors';
import {
  checkJobReceipt,
  listJobCommands,
  listJobs,
  listPlans,
  runStates,
  type JobReceipt,
} from '../../api/jobs';
import { features } from '../../config/features';
import { onExposureRevoked } from '../../exposure/identity';
import { ACCENTS } from '../../theme/tokens';
import CursorButtons from '../CursorButtons';
import PageHeader from '../PageHeader';
import ScopedPanel from '../ScopedPanel';
import { useCatalogOrigin } from '../adv/useCatalogOrigin';
import { Controls, Digest, Gate, JobError, Status } from './JobParts';
import {
  failureMessage,
  actionNames,
  privateQuery,
  short,
  stateName,
  time,
  useJobAccess,
} from './jobPresentation';
import './jobs.css';

const tabs = {
  runs: '运行记录',
  plans: '已登记计划',
  commands: '我的回执',
  legacy: '旧作业与配置',
};
type PageState = { tab: keyof typeof tabs; stack: string[]; state: string };
const first: PageState = { tab: 'runs', state: '', stack: [] };
const history = new Map<string, PageState>();
onExposureRevoked(() => history.clear());

function Command({ row }: { row: JobReceipt }) {
  return (
    <div className="action-note">
      <div className="obs-line">
        <Status state={row.state} />
        <strong>{actionNames[row.action]}</strong> · {time(row.updatedAt)} · 回执版本 {row.version}
      </div>
      <Typography.Text className="mono" copyable>
        {row.commandId}
      </Typography.Text>
      <span>
        计划 {short(row.resourceId)} {row.reasonCode && ' · ' + failureMessage(row.reasonCode)}
      </span>
    </div>
  );
}

function Records({
  identity,
  view,
  change,
}: {
  identity: ExposureIdentity;
  view: PageState;
  change: (view: PageState) => void;
}) {
  const { tab, stack, state } = view;
  const [typed, setTyped] = useState('');
  const [lookup, setLookup] = useState('');
  const [restricted, setRestricted] = useState(false);
  const after = stack[stack.length - 1];
  const actions = useJobAccess(identity, tab === 'plans' && !restricted);
  const query = useQuery({
    ...privateQuery,
    queryKey: ['job-pages', identity, tab, after, state, lookup],
    enabled: !restricted,
    queryFn: async ({ signal }) => {
      if (tab === 'plans')
        return { type: tab, ...(await listPlans(identity, signal, after)) } as const;
      if (tab === 'commands') {
        if (lookup)
          return {
            type: tab,
            items: [await checkJobReceipt(identity, lookup, signal)],
            asOf: null,
            nextCursor: null,
          } as const;
        return { type: tab, ...(await listJobCommands(identity, signal, after)) } as const;
      }
      return { type: 'runs', ...(await listJobs(identity, signal, after, state)) } as const;
    },
  });
  const fail =
    actions.error && [401, 403].includes(toApiError(actions.error).status ?? 0)
      ? actions.error
      : query.error;
  const data = !restricted && !fail && query.isSuccess ? query.data : null;
  const nav = useCatalogOrigin(!!data && !query.isFetching);
  const refresh = () => {
    void query.refetch();
    if (tab === 'plans' && features.jobCommands) void actions.refetch();
  };
  const reset = () => {
    setRestricted(false);
    setLookup('');
    setTyped('');
    change({ ...view, stack: [] });
    if (!lookup && !after) refresh();
  };
  const setStack = (stack: string[]) => change({ ...view, stack });
  const link = (id: string, key: string) => (
    <Link to={'/ops/runs/' + id} {...nav.origin(key)}>
      查看运行
    </Link>
  );
  if (restricted)
    return (
      <Alert
        showIcon
        type="warning"
        message="访问权限已变化，运行资料已隐藏"
        action={<Button onClick={reset}>重新核对权限</Button>}
      />
    );
  return (
    <div className="obs-panel job-panel" ref={nav.root}>
      <div className="job-toolbar">
        <div className="obs-line">
          {tab === 'runs' && (
            <Select
              aria-label="运行状态"
              value={state}
              onChange={(state) => change({ ...view, state, stack: [] })}
              options={[
                { value: '', label: '全部状态' },
                ...runStates.map((value) => ({ value, label: stateName(value) })),
              ]}
            />
          )}
          {tab === 'commands' && (
            <>
              <Input
                className="obs-filter"
                aria-label="回执编号"
                placeholder="按原命令号查询"
                allowClear
                autoComplete="off"
                value={typed}
                maxLength={36}
                onChange={(event) => {
                  setTyped(event.target.value);
                  if (lookup) setLookup('');
                }}
                onPressEnter={() =>
                  validCommandId(typed.trim()) && setLookup(typed.trim().toLowerCase())
                }
              />
              <Button
                disabled={!validCommandId(typed.trim())}
                onClick={() => {
                  setStack([]);
                  setLookup(typed.trim().toLowerCase());
                }}
              >
                按号查询
              </Button>
              {lookup && <Button onClick={reset}>全部回执</Button>}
            </>
          )}
          {tab === 'plans' && <span>预检只检查计划和依赖，运行后按策略核对质量。</span>}
          {data && (
            <span>
              {data.items.length} 条
              {data.asOf ? ' · 创建截至 ' + time(data.asOf) + ' · 当前状态' : ''}
            </span>
          )}
        </div>
        <Button loading={query.isFetching} onClick={refresh}>
          刷新{tabs[tab]}
        </Button>
      </div>
      {query.isPending && <Spin aria-label="正在读取作业" />}
      {fail && <JobError error={fail} retry={reset} />}
      {actions.error && !fail && (
        <Alert type="warning" message="暂时无法确认操作权限，保留只读结果" showIcon />
      )}
      {data && !data.items.length && <Empty description={'暂无' + tabs[tab]} />}
      {data?.type === 'runs' &&
        data.items.map((run) => (
          <article className="job-record" data-row-key={run.runId} key={run.runId}>
            <div className="job-toolbar">
              <div className="obs-line">
                <h2>发布巡检</h2>
                <Status state={run.state} />
                <Gate run={run} />
                {run.blocked.length > 0 && <Tag color="warning">{run.blocked.length} 项受阻</Tag>}
                {run.expired && run.state === 'RUNNING' && <Status state="EXPIRED" />}
              </div>
              {link(run.runId, run.runId)}
            </div>
            <div className="job-facts">
              <span>
                业务窗口 <b>{time(run.window)}</b>
              </span>
              <span>
                创建于 <b>{time(run.createdAt)}</b>
              </span>
              <span>
                版本 <b>{run.version}</b> · 尝试 <b>{run.fence}</b>
              </span>
            </div>
            <div className="obs-line">
              <span className="mono">{run.runId}</span>
              <span>数据集 {short(run.datasetId)}</span>
              {run.failureCode && (
                <span className="job-error" title={run.failureCode}>
                  {failureMessage(run.failureCode)}
                </span>
              )}
            </div>
          </article>
        ))}
      {data?.type === 'plans' &&
        data.items.map((p) => (
          <article className="job-record" key={p.planId} data-row-key={p.planId}>
            <div className="job-toolbar">
              <div className="obs-line">
                <h2>发布巡检</h2>
                {p.runId ? (
                  <Status state={p.state!} />
                ) : (
                  <Tag color={p.validated ? 'success' : 'default'}>
                    {p.validated ? '本人预检通过' : '待预检'}
                  </Tag>
                )}
              </div>
              {p.runId && link(p.runId, p.planId)}
            </div>
            <Digest plan={p} />
            {!p.runId && (
              <Controls
                key={p.planId}
                identity={identity}
                plan={p}
                allowed={
                  actions.isSuccess && !query.isFetching && !actions.isFetching ? actions.data : []
                }
                reload={refresh}
                restrict={() => setRestricted(true)}
              />
            )}
          </article>
        ))}
      {data?.type === 'commands' &&
        data.items.map((row) => (
          <article
            className="job-record job-toolbar"
            data-row-key={row.commandId}
            key={row.commandId}
          >
            <Command row={row} />
            {row.resultRef && link(row.resultRef, row.commandId)}
          </article>
        ))}
      {data && !lookup && (
        <CursorButtons label={tabs[tab]} stack={stack} next={data.nextCursor} onChange={setStack} />
      )}
    </div>
  );
}

function Center({ identity, legacy }: { identity: ExposureIdentity; legacy: ReactNode }) {
  const { key } = useLocation();
  const [view, change] = useState(() => history.get(key) ?? first);
  useEffect(() => {
    history.set(key, view);
    if (history.size > 32) history.delete(history.keys().next().value!);
  }, [view, key]);
  return (
    <div className="obs-page">
      <PageHeader
        title="作业与质量"
        accent={ACCENTS.rank}
        description="核对数据版本、检查点和当前质量，按原号追踪每次操作。"
        extra={
          <div className="obs-line">
            {features.quality && <Link to="/data-quality">数据质量中心</Link>}
            {features.tuning && <Link to="/ops?tab=tuning">热配置</Link>}
            {features.readiness && <Link to="/diagnosis">查看模型就绪情况</Link>}
          </div>
        }
      />
      <Tabs
        className="job-tabs"
        activeKey={view.tab}
        onChange={(key) => change({ ...first, tab: key as PageState['tab'] })}
        items={Object.entries(tabs).map(([key, label]) => ({ key, label }))}
      />
      {view.tab === 'legacy' ? (
        legacy
      ) : (
        <Records key={view.tab} identity={identity} view={view} change={change} />
      )}
    </div>
  );
}
export default function JobCenter({ legacy }: { legacy: ReactNode }) {
  return (
    <ScopedPanel>
      {(identity) => <Center key={identity.epoch} identity={identity} legacy={legacy} />}
    </ScopedPanel>
  );
}
