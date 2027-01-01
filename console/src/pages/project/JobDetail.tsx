import { Versions } from '../reports/ReleaseReports';
import { useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { Alert, Button, Empty, Select, Spin, Tag, Typography } from 'antd';
import { Link, useNavigate, useParams } from 'react-router-dom';
import { validCommandId } from '../../api/contract';
import { toApiError } from '../../api/errors';
import type { ExposureIdentity } from '../../api/exposure';
import { jobDetail, type RunDetail } from '../../api/jobs';
import PageHeader from '../../components/PageHeader';
import ScopedPanel from '../../components/ScopedPanel';
import { useCatalogOrigin } from '../../components/adv/useCatalogOrigin';
import { Controls, Digest, Gate, JobError, Status } from '../../components/jobs/JobParts';
import {
  failureMessage,
  stepLabel,
  privateQuery,
  time,
  useJobAccess,
} from '../../components/jobs/jobPresentation';
import { features } from '../../config/features';
import { ACCENTS } from '../../theme/tokens';
import '../../components/jobs/jobs.css';

const metrics = new Map(
  Object.entries({
    ADOPTION: '实际采用率',
    AGE_SECONDS: '特征年龄（秒）',
    COVERAGE: '索引覆盖率',
    FALLBACK: '回退率',
    ITEM_INDEX: '物品索引',
    ITEM_NONDEFAULT: '物品非默认值',
    MEMBER_MATCH: '版本匹配率',
    MOVIES: '影片总数',
    ON_TIME: '按时返回率',
    PARITY: '离在线一致性',
    RATINGS: '评分总数',
    UNIQUE_SHARE: '独有候选占比',
    USER_INDEX: '用户索引',
    USER_NONDEFAULT: '用户非默认值',
    VERSION_MATCH: '版本一致性',
  }),
);

function Quality({ rows }: { rows: RunDetail['metrics'] }) {
  const [strategy, filter] = useState('');
  const [status, choose] = useState('');
  if (!rows.length) return <Empty description="暂无可核验的质量报告" />;
  const passed = rows.filter((r) => r.currentStatus === 'PASSED').length;
  const critical = rows.filter((r) => r.required && r.currentStatus !== 'PASSED').length;
  const active = rows.filter((r) => r.alarm).length;
  const selected = rows.filter(
    (row) =>
      (!strategy || row.strategy === strategy) &&
      (!status ||
        (status === 'alarm'
          ? row.alarm
          : status === 'block'
            ? row.required && row.currentStatus !== 'PASSED'
            : row.currentStatus === status)),
  );
  return (
    <>
      <div className="obs-grid">
        <div>
          当前达标
          <br />
          <strong>
            {passed} / {rows.length}
          </strong>
        </div>
        <div>
          必需项未通过
          <br />
          <strong>{critical}</strong>
        </div>
        <div>
          缺样本
          <br />
          <strong>{rows.filter((r) => r.currentStatus === 'NO_DATA').length}</strong>
        </div>
        <div>
          本次关联的活跃告警
          <br />
          <strong>{active}</strong>
        </div>
      </div>
      <div className="obs-line">
        <Select
          value={strategy}
          onChange={filter}
          aria-label="策略"
          options={[
            { value: '', label: '全部策略' },
            ...Array.from(new Set(rows.map((r) => r.strategy)))
              .sort()
              .map((value) => ({ value, label: value === 'ALL' ? '基础项' : value })),
          ]}
        />
        <Select
          value={status}
          onChange={choose}
          aria-label="质量状态"
          options={[
            ['', '全部结果'],
            ['block', '必需项未通过'],
            ['alarm', '活跃告警'],
            ['NO_DATA', '缺样本'],
            ['STALE', '已过期'],
            ['BREACHED', '未达标'],
            ['UNKNOWN', '待核实'],
            ['PASSED', '达标'],
          ].map(([value, label]) => ({ value, label }))}
        />
        <span role="status">
          {selected.length} 项 · {rows[0].target} · {rows[0].policy}
        </span>
      </div>
      {!selected.length ? (
        <Empty description="没有符合条件的检查项" />
      ) : (
        <table className="job-table" aria-label="质量明细">
          <thead>
            <tr>
              <th>策略与指标</th>
              <th>分子 / 分母</th>
              <th>门槛</th>
              <th>观测与有效期</th>
              <th>当前判定</th>
            </tr>
          </thead>
          <tbody>
            {selected.map((row) => (
              <tr key={row.strategy + '/' + row.metric}>
                <td data-label="策略与指标">
                  <div>
                    <b>
                      {row.strategy === 'ALL' ? '基础' : row.strategy} ·{' '}
                      {metrics.get(row.metric) ?? row.metric}
                    </b>
                    <div className="action-note">
                      {row.source} · {row.required ? '必需' : '可选'}
                    </div>
                  </div>
                </td>
                <td data-label="分子 / 分母">
                  {row.numerator} / {row.denominator}
                </td>
                <td data-label="门槛">
                  {row.direction === 'MIN' ? '≥' : '≤'} {row.threshold}
                </td>
                <td data-label="观测与有效期">
                  <div>
                    {time(row.observedAt)}
                    <div className="action-note">至 {time(row.validUntil)}</div>
                  </div>
                </td>
                <td data-label="当前判定">
                  <div>
                    <Status state={row.currentStatus} />
                    {row.status !== row.currentStatus && <span>原判达标</span>}
                    <div className="action-note">
                      {row.alarm
                        ? '告警中'
                        : row.transition === 'RECOVER'
                          ? '本次恢复'
                          : row.transition === 'OPEN'
                            ? '本次告警'
                            : row.alarm == null
                              ? '非最新报告'
                              : ''}
                    </div>
                  </div>
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </>
  );
}

function Run({ identity, id }: { identity: ExposureIdentity; id: string }) {
  const [restricted, hide] = useState(false);
  const view = useQuery({
    ...privateQuery,
    queryKey: ['job', identity, id],
    enabled: !restricted,
    queryFn: ({ signal }) => jobDetail(identity, signal, id),
  });
  const access = useJobAccess(identity, !restricted);
  const error =
    access.error && [401, 403].includes(toApiError(access.error).status ?? 0)
      ? access.error
      : view.error;
  const refresh = () => {
    hide(false);
    void view.refetch();
    if (features.jobCommands) void access.refetch();
  };
  if (restricted)
    return (
      <Alert
        type="warning"
        showIcon
        message="访问权限已变化，运行资料已隐藏"
        action={<Button onClick={refresh}>重新核对权限</Button>}
      />
    );
  if (error) return <JobError error={error} retry={refresh} />;
  if (!view.isSuccess) return <Spin aria-label="正在读取运行记录" />;
  const { run, steps, attempts, moreAttempts, metrics } = view.data;
  return (
    <>
      <section className="obs-panel job-panel">
        <div className="job-toolbar">
          <div className="obs-line">
            <h2>发布巡检</h2>
            <Status state={run.state} />
            <Gate run={run} />
            <span>
              版本 {run.version} · 读取于 {time(view.dataUpdatedAt)}
            </span>
          </div>
          <Button loading={view.isFetching} onClick={refresh}>
            刷新运行
          </Button>
        </div>
        <div className="action-note">
          <Typography.Text copyable className="mono">
            {run.runId}
          </Typography.Text>
          <span>
            创建于 {time(run.createdAt)} {run.finishedAt && ' · 结束于 ' + time(run.finishedAt)}
          </span>
        </div>
        {features.quality && (
          <>
            <Versions run={run} />
            <div className="obs-line">
              <Link to={'/reports/release-audit?run=' + run.runId}>查看巡检文件</Link>
              <Link to="/alerts?source=data-quality">查看当前质量告警</Link>
              <span>仅按时间窗核对，不能据此认定原因。执行器暂停后先按原号查询回执。</span>
            </div>
          </>
        )}
        {run.failureCode && (
          <Alert type="error" showIcon message={failureMessage(run.failureCode)} />
        )}
        {run.leaseUntil && (
          <div>
            尝试 {run.fence} · 租约
            {run.expired ? '已到期，可核对检查点后续办' : '有效至 ' + time(run.leaseUntil)}
          </div>
        )}
        {run.blocked.length > 0 && (
          <Alert showIcon type="warning" message={'受阻策略 · ' + run.blocked.join('、')} />
        )}
        <details>
          <summary>查看计划及输入摘要</summary>
          <Digest plan={run} />
        </details>
        {access.error && <Alert type="warning" showIcon message="无法确认操作权限，保留只读结果" />}
        <Controls
          key={run.version}
          plan={run}
          identity={identity}
          reload={refresh}
          restrict={() => hide(true)}
          allowed={access.isSuccess && !access.isFetching && !view.isFetching ? access.data : []}
        />
      </section>
      <section className="obs-panel job-panel">
        <div className="obs-line">
          <h2>步骤与检查点</h2>
          <span>按依赖顺序展示已提交分区</span>
        </div>
        {steps.map((step, index) => (
          <article className="job-record" key={step.step}>
            <div className="obs-line">
              <Status state={step.state} />
              <b>{stepLabel(step.step)}</b>
              {features.quality && index > 0 && (
                <span>前序 {stepLabel(steps[index - 1].step)}</span>
              )}
              <span>
                已提交 {step.committed} / {step.parts}
              </span>{' '}
              <span>{time(step.updatedAt)}</span>
            </div>
            {step.checkpointRef && (
              <details>
                <summary>最近检查点</summary>
                <Typography.Text className="mono" copyable>
                  {step.checkpointRef}
                </Typography.Text>
              </details>
            )}
          </article>
        ))}
        {!steps.length && <Empty description="暂无步骤记录" />}
      </section>
      <section className="obs-panel job-panel">
        <div className="obs-line">
          <h2>执行尝试</h2>
          {moreAttempts && <span>仅显示最近 100 次</span>}
        </div>
        {attempts.map((a) => (
          <article className="job-record" key={a.fence}>
            <div className="obs-line">
              <b>第 {a.fence} 次</b>
              <Status state={a.state} />
              {a.failureCode && (
                <Tag color="error" title={failureMessage(a.failureCode)}>
                  {a.failureCode}
                </Tag>
              )}
              {time(a.startedAt)}
              {a.finishedAt && ' 至 ' + time(a.finishedAt)}
            </div>
            <div className="action-note">
              触发来源 {a.triggerRef} · 追踪号 {a.traceId}
            </div>
          </article>
        ))}
        {!attempts.length && <Empty description="暂无执行尝试" />}
      </section>
      <section className="obs-panel job-panel">
        <div className="obs-line">
          <h2>质量明细</h2>按读取时刻核验，过期后需重新巡检。
        </div>
        <Quality rows={metrics} />
      </section>
    </>
  );
}

export default function JobDetail() {
  const { runId } = useParams();
  const { source } = useCatalogOrigin(false);
  const navigate = useNavigate();
  return (
    <div className="obs-page">
      <PageHeader
        title="运行详情"
        accent={ACCENTS.rank}
        extra={
          source === '/reports/release-audit' ? (
            <Button onClick={() => navigate(-1)}>返回巡检文件</Button>
          ) : source === '/ops' ? (
            <Button onClick={() => navigate(-1)}>返回作业列表</Button>
          ) : (
            <Link to="/ops">返回作业列表</Link>
          )
        }
      />
      {features.jobRuns && validCommandId(runId) ? (
        <ScopedPanel>
          {(identity) => <Run key={identity.epoch + '/' + runId} identity={identity} id={runId} />}
        </ScopedPanel>
      ) : (
        <Alert type="warning" showIcon message="运行入口未启用或编号无效" />
      )}
    </div>
  );
}
