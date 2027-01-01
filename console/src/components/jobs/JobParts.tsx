import { useEffect, useRef, useState } from 'react';
import { Alert, Button, Modal, Tag, Typography } from 'antd';
import { actionNames, stateName, states, time } from './jobPresentation';
import type { ExposureIdentity } from '../../api/exposure';
import { toApiError } from '../../api/errors';
import { type Job, type JobAction, type JobPlan } from '../../api/jobs';
import {
  isOutstanding,
  queryVersionCommand,
  submitVersionCommand,
  type CommandResource,
} from '../../api/versionCommands';
import { features } from '../../config/features';
import { exposureEpoch } from '../../exposure/identity';
import { useCommandRecovery, useVersionReceipt } from '../../hooks/useVersionReceipt';
import CommandReceipt from '../CommandReceipt';

export function Status({ state }: { state: string }) {
  return <Tag color={states[state]?.[1]}>{stateName(state)}</Tag>;
}
const confirmNotes = {
  VALIDATE: '核对登记文件、摘要、范围和步骤依赖。数据质量将在实际运行中检查。',
  RUN: '执行此窗口的发布巡检并写入质量账。完成后仍需核对各策略的门槛。',
  RESUME: '从已提交的分区继续，新的执行尝试会接管原租约。请核对原失败步骤。',
  CANCEL: '取消后将停止启动后续步骤，已提交的检查点和结果保留。此操作无法撤回。',
};
export function Gate({ run }: { run: Job }) {
  if (run.baseReady === null) return <Tag>基础待核实</Tag>;
  return (
    <Tag color={run.baseReady ? 'success' : 'error'}>基础{run.baseReady ? '达标' : '受阻'}</Tag>
  );
}

export function Digest({ plan }: { plan: JobPlan | Job }) {
  return (
    <div className="action-note">
      <span>
        业务窗口 {time(plan.window)} · 修订 {plan.revision}
      </span>
      {(
        [
          ['计划', plan.planId],
          ['数据集', plan.datasetId],
          ['输入', plan.inputDigest],
        ] as const
      ).map(([name, value]) => (
        <div key={name}>
          {name}{' '}
          <Typography.Text copyable className="mono">
            {value}
          </Typography.Text>
        </div>
      ))}
    </div>
  );
}

export function JobError({ error, retry }: { error: unknown; retry: () => void }) {
  const info = toApiError(error);
  return (
    <Alert
      showIcon
      type="warning"
      message={info.status === 409 ? '状态或游标已变化，请从首批重新核对。' : info.message}
      action={<Button onClick={retry}>重新读取</Button>}
    />
  );
}

type Props = {
  identity: ExposureIdentity;
  plan: JobPlan | Job;
  allowed: JobAction[];
  reload: () => void;
  restrict: () => void;
};
function Operation({
  identity,
  plan,
  allowed,
  reload,
  restrict,
  action,
  control = false,
}: Props & { action?: JobAction; control?: boolean }) {
  const resource: CommandResource = { kind: 'job', id: plan.planId, control };
  const receipt = useVersionReceipt(resource);
  const recovery = useCommandRecovery(identity, resource);
  const pending = isOutstanding(receipt);
  const [confirmation, setConfirmation] = useState<JobAction>();
  const [failure, setFailure] = useState('');
  const [open, setOpen] = useState(false);
  const ready = recovery.ready && action && allowed.includes(action) && !pending;
  const handlers = useRef({ reload, restrict });
  useEffect(() => {
    handlers.current = { reload, restrict };
  }, [reload, restrict]);

  // 只轮询服务端确认已受理的原号。网络未明时等待显式回查，禁止在超时后重发。
  useEffect(() => {
    if (receipt?.state !== 'PENDING') return;
    const abort = new AbortController();
    let timer = 0;
    let times = 0;
    const check = async () => {
      try {
        const result = await queryVersionCommand(
          identity,
          { kind: 'job', id: plan.planId, control },
          receipt.id,
          abort.signal,
        );
        if (abort.signal.aborted || identity.epoch !== exposureEpoch()) return;
        if (!isOutstanding(result)) handlers.current.reload();
        else if (++times < 4) timer = window.setTimeout(check, 3000);
      } catch (error) {
        if (abort.signal.aborted || identity.epoch !== exposureEpoch()) return;
        if ([401, 403].includes(toApiError(error).status ?? 0)) handlers.current.restrict();
        else setFailure('自动核对暂停，请按原号查询。');
      }
    };
    timer = window.setTimeout(check, 2000);
    return () => {
      abort.abort();
      window.clearTimeout(timer);
    };
  }, [identity, plan.planId, control, receipt?.state, receipt?.id]);

  const submit = async () => {
    if (!ready || !confirmation || confirmation !== action) return;
    setConfirmation(undefined);
    setOpen(true);
    setFailure('');
    try {
      const { pipeline, planId, datasetId, window, runId } = plan;
      const result = await submitVersionCommand(identity, resource, {
        action: confirmation,
        expectedVersion: runId ? plan.version : '0',
        changes: { pipeline, planId, datasetId, window, ...(runId ? { runId } : {}) },
      });
      if (identity.epoch === exposureEpoch() && !isOutstanding(result)) reload();
    } catch (error) {
      if (identity.epoch !== exposureEpoch()) return;
      const info = toApiError(error);
      if (info.status === 401 || info.status === 403) restrict();
      else setFailure(info.message);
    }
  };
  if (!action && !receipt && !open) return null;
  return (
    <div className="command-detail">
      {recovery.failed && (
        <Alert type="warning" message="无法恢复本标签未决号，暂停新操作，请按原号核对" />
      )}
      <div className="catalog-links">
        {action && allowed.includes(action) && (
          <Button
            type={control ? 'default' : 'primary'}
            danger={control}
            disabled={!ready}
            onClick={() => setConfirmation(action)}
          >
            {actionNames[action]}
          </Button>
        )}
        {receipt?.jobAction && <span>{actionNames[receipt.jobAction]}回执</span>}
        {!receipt && action && allowed.includes(action) && (
          <Button type="link" onClick={() => setOpen(!open)}>
            {open ? '收起' : control ? '核对取消命令' : '核对原命令'}
          </Button>
        )}
      </div>
      {(receipt || open) && (
        <CommandReceipt
          identity={identity}
          resource={resource}
          onRestricted={restrict}
          onChecked={(result) => {
            setFailure('');
            if (!isOutstanding(result)) reload();
          }}
        />
      )}
      {failure && <Alert type="warning" showIcon message={failure} />}
      <Modal
        open={!!confirmation && !!ready && confirmation === action}
        title={confirmation && '确认' + actionNames[confirmation]}
        onCancel={() => setConfirmation(undefined)}
        onOk={submit}
        okText="确认提交"
        cancelText="返回核对"
        okButtonProps={{ danger: control }}
        maskClosable={false}
      >
        {confirmation && (
          <div className="command-detail">
            <p>{confirmNotes[confirmation]}</p>
            {plan.runId && (
              <div>
                运行 {plan.runId} · 版本 {plan.version}
              </div>
            )}
            <Digest plan={plan} />
          </div>
        )}
      </Modal>
    </div>
  );
}

export function Controls(props: Props) {
  const p = props.plan;
  const action: JobAction | undefined = !p.runId
    ? 'validated' in p && p.validated
      ? 'RUN'
      : 'VALIDATE'
    : 'expired' in p && (p.state === 'FAILED' || (p.state === 'RUNNING' && p.expired))
      ? 'RESUME'
      : undefined;
  if (!features.jobCommands && !features.quality) return null;
  return (
    <>
      <Operation {...props} action={action} />
      {p.runId && (
        <Operation {...props} control action={p.state === 'RUNNING' ? 'CANCEL' : undefined} />
      )}
    </>
  );
}
