import { useQuery } from '@tanstack/react-query';
import { useState } from 'react';
import CursorButtons from '../../components/CursorButtons';
import { onExposureRevoked } from '../../exposure/identity';
import { Link, useSearchParams, useLocation } from 'react-router-dom';
import { Empty, Select, Spin } from 'antd';
import type { ExposureIdentity } from '../../api/exposure';
import { validCommandId } from '../../api/contract';
import { listJobs, runStates, jobDetail, type Job } from '../../api/jobs';
import { eventWindow } from '../../api/quality';
import { features } from '../../config/features';
import {
  privateQuery,
  failureMessage,
  time,
  stateName,
} from '../../components/jobs/jobPresentation';
import { Gate, Status, JobError } from '../../components/jobs/JobParts';
import { useCatalogOrigin } from '../../components/adv/useCatalogOrigin';
import PageHeader from '../../components/PageHeader';
import ScopedPanel from '../../components/ScopedPanel';
import CsvTable from '../../components/reports/CsvTable';
import '../../components/jobs/jobs.css';

export function Versions({ run }: { run: Job }) {
  return (
    <div className="action-note">
      {run.recordedAt ? (
        <>
          <span>
            生成于 {time(run.recordedAt)} · 特征代 {run.featureRelease}
          </span>
          <span>特征摘要 {run.featureSha}</span>
          <span>排序模型 {run.rankSha ?? '未绑定'}</span>
        </>
      ) : (
        <span>未取得发布凭据，无法确认模型版本</span>
      )}
      <div className="obs-line">
        {features.registry && run.featureSha && (
          <Link to={'/features?digest=' + run.featureSha}>核对特征版本</Link>
        )}
        {features.registry && run.rankSha && (
          <Link to={'/models?digest=' + run.rankSha}>核对模型制品</Link>
        )}
        {features.readiness && <Link to="/diagnosis">检查实例就绪</Link>}
        {features.incidents && (
          <Link
            to={eventWindow(
              Date.parse(run.recordedAt ?? run.finishedAt ?? run.createdAt),
              'data-quality',
            )}
          >
            同窗质量事件及处置
          </Link>
        )}
      </div>
    </div>
  );
}

function File({ id, identity }: { id: string; identity: ExposureIdentity }) {
  const q = useQuery({
    ...privateQuery,
    queryKey: ['release-file', identity, id],
    queryFn: ({ signal }) => jobDetail(identity, signal, id),
  });
  const nav = useCatalogOrigin(q.isSuccess);
  if (q.error) return <JobError error={q.error} retry={() => void q.refetch()} />;
  if (!q.data) return <Spin />;
  const { run, metrics } = q.data;
  const name = 'release-' + id + '.csv';
  return (
    <div className="obs-panel job-panel" ref={nav.root}>
      <div className="job-toolbar">
        <Status state={run.state} />
        <Link {...nav.origin(id)} to={'/ops/runs/' + id}>
          查看生成作业与恢复条件
        </Link>
      </div>
      <strong>{run.state === 'SUCCEEDED' && metrics.length ? name : '生成记录 ' + id}</strong>
      <span>
        业务截止 {time(run.window)} · 修订 {run.revision}
      </span>
      <Versions run={run} />
      {run.failureCode && <span>{failureMessage(run.failureCode)}</span>}
      {metrics.length && run.state === 'SUCCEEDED' ? (
        <CsvTable
          confirmExport={async () => {
            const result = await q.refetch();
            return (
              result.isSuccess &&
              result.data.run.version === run.version &&
              JSON.stringify(result.data.metrics) === JSON.stringify(metrics)
            );
          }}
          table={{
            fileName: name,
            category: 'other',
            columns: [
              '规则',
              '策略',
              '指标',
              '分子',
              '分母',
              '门槛方向',
              '阈值',
              '观测',
              '有效至',
              '生成时',
              '读取时',
            ],
            rows: metrics.map((m) => [
              m.policy,
              m.strategy,
              m.metric,
              m.numerator,
              m.denominator,
              m.direction,
              m.threshold,
              m.observedAt,
              m.validUntil,
              m.status,
              m.currentStatus,
            ]),
          }}
        />
      ) : (
        <Empty description="没有已完成的指标文件，保留作业及检查点查询" />
      )}
    </div>
  );
}
const batches = new Map<string, string[]>();
onExposureRevoked(() => batches.clear());
function Runs({ identity }: { identity: ExposureIdentity }) {
  const [params, set] = useSearchParams();
  const state = runStates.find((s) => s === params.get('state'));
  const { key } = useLocation();
  const [stack, update] = useState(() => batches.get(key) ?? []);
  const cursor = stack.at(-1);
  function change(next: string[]) {
    update(next);
    batches.set(key, next);
    if (batches.size > 32) batches.delete(batches.keys().next().value!);
  }
  const q = useQuery({
    ...privateQuery,
    queryKey: ['release-files', identity, state, cursor],
    queryFn: ({ signal }) => listJobs(identity, signal, cursor, state),
  });
  const nav = useCatalogOrigin(q.isSuccess);
  return (
    <div ref={nav.root} className="obs-panel job-panel">
      <Select
        aria-label="生成状态"
        value={state ?? ''}
        onChange={(state) => {
          update([]);
          set({ state });
        }}
        options={[
          { label: '全部生成状态', value: '' },
          ...runStates.map((value) => ({ value, label: stateName(value) })),
        ]}
      />
      {q.error ? (
        <JobError error={q.error} retry={() => void q.refetch()} />
      ) : !q.data ? (
        <Spin />
      ) : !q.data.items.length ? (
        <Empty description="没有匹配的巡检" />
      ) : (
        q.data.items.map((r) => (
          <article className="job-record" key={r.runId} data-row-key={r.runId}>
            <div className="job-toolbar">
              <div>
                <Status state={r.state} />
                <Gate run={r} />
              </div>
              截止 {time(r.window)} · 修订 {r.revision}
            </div>
            <Link {...nav.origin(r.runId)} to={'/reports/release-audit?run=' + r.runId}>
              {r.state === 'SUCCEEDED' ? 'release-' + r.runId + '.csv' : '生成记录 ' + r.runId}
            </Link>
            {r.failureCode && <span>{failureMessage(r.failureCode)}</span>}
          </article>
        ))
      )}
      <CursorButtons
        label="巡检文件"
        stack={stack}
        next={q.isSuccess ? q.data.nextCursor : null}
        onChange={change}
      />
    </div>
  );
}
export default function ReleaseReports() {
  const [params] = useSearchParams();
  const id = params.get('run');
  return (
    <div className="obs-page">
      <PageHeader
        title="发布巡检报表"
        description="从授权运行账按运行号生成 CSV。失败记录只提供原作业回查，时间相近不代表因果。"
        extra={<Link to="/data-quality">数据质量中心</Link>}
      />
      <ScopedPanel>
        {(identity) =>
          id === null ? (
            <Runs identity={identity} />
          ) : validCommandId(id) ? (
            <File id={id} identity={identity} />
          ) : (
            <Empty description="运行号无效" />
          )
        }
      </ScopedPanel>
    </div>
  );
}
