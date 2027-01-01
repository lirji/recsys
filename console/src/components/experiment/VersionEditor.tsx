import Readiness from '../jobs/Readiness';
import { useRef, useState } from 'react';
import { Alert, Button, Card, InputNumber, Modal, Select, Space, Spin, Switch } from 'antd';
import { useQuery } from '@tanstack/react-query';
import type { ExposureIdentity } from '../../api/exposure';
import { toApiError } from '../../api/errors';
import { features } from '../../config/features';
import { exposureEpoch } from '../../exposure/identity';
import {
  applyExperimentCommand,
  experimentResource,
  getVersion,
  getVersions,
  type ChangeCommand,
  type Version,
  type Snapshot,
} from '../../api/experimentVersions';
import { isOutstanding, type VersionReceipt } from '../../api/versionCommands';
import { useVersionReceipt } from '../../hooks/useVersionReceipt';
import CommandReceipt from '../CommandReceipt';
import PageHeader from '../PageHeader';
import ScopedPanel from '../ScopedPanel';
import SnapshotSummary from './SnapshotSummary';
import {
  draftPlan,
  snapshotDiff,
  type Difference,
  type Draft,
  type FieldValue,
} from './versionDraft';
import { ACCENTS } from '../../theme/tokens';

const actionLabel = { APPLY: '提交实验变更', CLEAR: '清除全部覆盖', ROLLBACK: '回滚到所选版本' };
const valueText = (v?: FieldValue) =>
  v === undefined
    ? '无此项'
    : v === null
      ? '待填写'
      : typeof v === 'boolean'
        ? v
          ? '开'
          : '关'
        : String(v);

function Differences({ items }: { items: Difference[] }) {
  return (
    <div className="command-detail">
      {items.map((item) => (
        <div key={item.key} className="catalog-links">
          <strong>{item.label}</strong>
          <span>
            {valueText(item.from)} → {valueText(item.to)}
          </span>
        </div>
      ))}
    </div>
  );
}

function RollbackDiff({ snapshot, target }: { snapshot: Snapshot; target: Version }) {
  const { rows, saltChanges } = snapshotDiff(snapshot, target.snapshot);
  return (
    <div className="command-detail">
      <strong>目标版本 {target.version}</strong>
      {rows.length ? <Differences items={rows} /> : <span>开关、权重和覆盖项相同</span>}
      {saltChanges.length > 0 && <span>分桶盐有变化的层 {saltChanges.join('、')}</span>}
      <SnapshotSummary snapshot={target.snapshot} />
    </div>
  );
}

type Proposal = { version: string; intent: ChangeCommand };
function Workspace({ identity }: { identity: ExposureIdentity }) {
  const query = useQuery({
    queryKey: ['experiment-versions', identity],
    queryFn: ({ signal }) => getVersions(identity, signal),
    gcTime: 0,
    retry: false,
    staleTime: 0,
    refetchOnReconnect: false,
  });
  const [target, setTarget] = useState('');
  const [draft, setDraft] = useState<Draft>();
  const [proposal, setProposal] = useState<Proposal>();
  const [conflict, setConflict] = useState(false);
  const [issue, setIssue] = useState('');
  const [busy, setBusy] = useState(false);
  const lock = useRef(false);
  const recent = useVersionReceipt(experimentResource);
  const pending = isOutstanding(recent);
  const data = query.isSuccess ? query.data : undefined;
  const versions = data?.versions.filter((v) => v.version !== data.version) ?? [];
  const targetAvailable = versions.some((v) => v.version === target);
  const history = useQuery({
    queryKey: ['experiment-version', identity, target],
    queryFn: ({ signal }) => getVersion(identity, target, signal),
    enabled: targetAvailable,
    gcTime: 0,
    staleTime: 0,
    retry: false,
  });
  const selected = targetAvailable && history.isSuccess ? history.data : undefined;
  const stale = conflict || !!(draft && draft.version !== data?.version);
  const plan = data ? draftPlan(data.snapshot, draft?.fields) : undefined;
  // 完成回执先于读副本可见时，旧版本只能刷新。仍须允许以后出现的新版本正常编辑。
  const lagging = recent?.state === 'COMPLETED' && data?.version === recent.expectedVersion;
  const reading = busy || query.isFetching || pending || !!proposal;
  const locked = reading || lagging;
  const can = (action: ChangeCommand['action']) =>
    features.experimentCommands && data?.allowedActions.includes(action) === true;
  const change = (key: string, next: FieldValue) => {
    if (!data || locked || stale || !can('APPLY')) return;
    setDraft((prior) => {
      const fields = new Map(prior?.fields);
      fields.set(key, next);
      return { version: data.version, fields };
    });
  };

  // 先复读版本和动作权限，再显示确认框。服务端仍须在写入事务中比较 expectedVersion。
  const prepare = async (intent: ChangeCommand) => {
    if (lock.current || locked || !data || stale || !can(intent.action)) return;
    lock.current = true;
    setBusy(true);
    setIssue('');
    try {
      const current = await query.refetch();
      if (!current.isSuccess || identity.epoch !== exposureEpoch()) return;
      const changed = snapshotDiff(data.snapshot, current.data.snapshot);
      if (
        changed.rows.length > 0 ||
        changed.saltChanges.length > 0 ||
        current.data.version !== data.version ||
        !current.data.allowedActions.includes(intent.action) ||
        (intent.action === 'ROLLBACK' &&
          !current.data.versions.some((v) => v.version === intent.targetVersion))
      ) {
        setConflict(true);
        return;
      }
      setProposal({ intent, version: data.version });
    } finally {
      lock.current = false;
      setBusy(false);
    }
  };
  const checked = async (result: VersionReceipt) => {
    if (isOutstanding(result)) return;
    if (result.state === 'CONFLICT') setConflict(true);
    if (result.state === 'COMPLETED') {
      // 只消费刚提交的意图，不能等读副本更新后再清空，避免把已成功的命令误报为未提交。
      setDraft(undefined);
      setConflict(false);
      setIssue('');
      setTarget('');
    }
    await query.refetch();
  };
  const submit = async () => {
    if (
      lock.current ||
      pending ||
      !proposal ||
      !data ||
      proposal.version !== data.version ||
      !can(proposal.intent.action) ||
      (proposal.intent.action === 'ROLLBACK' && selected?.version !== proposal.intent.targetVersion)
    )
      return;
    lock.current = true;
    setBusy(true);
    try {
      const result = await applyExperimentCommand(identity, data, proposal.intent);
      if (identity.epoch === exposureEpoch()) {
        setProposal(undefined);
        await checked(result);
      }
    } catch (error) {
      if (identity.epoch === exposureEpoch()) {
        setIssue(toApiError(error).message);
        await query.refetch();
      }
    } finally {
      lock.current = false;
      setProposal(undefined);
      setBusy(false);
    }
  };
  const { status: queryStatus, message: publicMessage } = toApiError(query.error);
  const restricted = queryStatus === 403 || queryStatus === 401;
  const disabled = locked || stale || !can('APPLY');
  const field = (key: string, original: FieldValue) =>
    draft?.fields.has(key) ? draft.fields.get(key)! : original;
  const dirty = !!plan?.modified.length;
  const receiptPanel = !restricted && (
    <Card size="small" title="实验命令">
      <CommandReceipt
        key={recent?.id ?? 'manual'}
        identity={identity}
        resource={experimentResource}
        onChecked={(result, own) => {
          // 手工查历史编号仅显示该条回执，不能消耗新草稿。
          if (own && pending) void checked(result);
        }}
      />
    </Card>
  );
  return (
    <div className="obs-page">
      <PageHeader
        title="实验管理"
        accent={ACCENTS.rank}
        description="按版本核对变更。提交后需复读当前配置，各实例生效时间可能不同。"
        extra={
          <Button disabled={reading} onClick={() => void query.refetch()}>
            刷新当前版本
          </Button>
        }
      />
      {recent && receiptPanel}
      {query.isPending && <Spin />}
      {query.isError && <Alert showIcon type="error" message={publicMessage} />}
      {issue && !restricted && <Alert type="warning" showIcon message={issue} />}
      {data && plan && (
        <>
          {features.operations && (
            <Card title="放量保护" size="small">
              {data.guard ? (
                <>
                  <p>
                    审批 {data.guard.approval} · 成熟 {data.guard.mature} / 最低{' '}
                    {data.guard.minimum} ·{' '}
                    {data.guard.breached
                      ? '触发停止'
                      : data.guard.passed
                        ? '通过，提交时核验目标'
                        : '未通过'}
                  </p>
                  <p style={{ overflowWrap: 'anywhere' }}>
                    批准目标 {data.guard.target} · 有效期至 {data.guard.expiresAt}
                  </p>
                </>
              ) : (
                <p>缺少审批与护栏证明，不可向实验臂放量。</p>
              )}
              <p>影响当前配置集内符合分桶条件的请求。发布后需核对实例和实际采用。</p>
              {features.readiness && <Readiness />}
            </Card>
          )}
          {recent?.state === 'COMPLETED' && recent.version !== data.version && (
            <Alert
              type="warning"
              showIcon
              message={
                lagging
                  ? '当前配置仍是提交前的版本。请刷新当前版本后再修改。'
                  : '当前读取版本与命令结果不同，请核对生效时间和后续变更。'
              }
            />
          )}
          {stale && (
            <Alert
              type="warning"
              showIcon
              message="版本或操作权限已变化，原草稿未提交"
              description={`当前版本 ${data.version}。请核对差异后重新确认。`}
              action={
                <Button
                  disabled={locked || !!plan.invalid.length}
                  onClick={() => {
                    setConflict(false);
                    setProposal(undefined);
                    setDraft((d) => (d ? { ...d, version: data.version } : undefined));
                  }}
                >
                  以当前版本重新核对
                </Button>
              }
            />
          )}
          {!can('APPLY') && <span className="action-note">当前只可查看配置，未启用权重编辑。</span>}
          <Card
            title={`当前版本 ${data.version}`}
            extra={
              <Space wrap>
                <span>全局实验</span>
                <Switch
                  aria-label="全局实验开关"
                  disabled={disabled}
                  checked={field('', data.snapshot.enabled) === true}
                  onChange={(v) => change('', v)}
                />
              </Space>
            }
          >
            <div className="command-detail">
              {Object.entries(data.snapshot.staticLayers).map(([name, layer]) => (
                <section key={name} className="command-detail">
                  <div className="catalog-links">
                    <strong>{name}</strong>
                    <Switch
                      aria-label={name + ' 实验开关'}
                      disabled={disabled}
                      checked={field(name, layer.enabled) === true}
                      onChange={(v) => change(name, v)}
                    />
                  </div>
                  <div className="catalog-links">
                    {Object.entries(layer.variants).map(([variant, value]) => {
                      const key = name + '/' + variant;
                      const actual = field(key, value) as number | null;
                      const weights = Object.entries(layer.variants).map(([id, w]) =>
                        field(name + '/' + id, w),
                      );
                      const total = weights.reduce<number>((sum, v) => sum + Number(v), 0);
                      const base = Object.keys(layer.variants)[0] === variant;
                      const share =
                        !field('', data.snapshot.enabled) ||
                        !field(name, layer.enabled) ||
                        total === 0
                          ? base
                            ? '100'
                            : '0'
                          : ((100 * Number(actual)) / total).toFixed(1);
                      return (
                        <label key={key} className="catalog-links exp-variant">
                          {variant}
                          <InputNumber
                            min={0}
                            max={100}
                            aria-label={key + ' 权重'}
                            value={actual}
                            disabled={disabled}
                            onChange={(v) => change(key, v)}
                            status={value !== actual ? 'warning' : undefined}
                          />
                          {features.operations && (
                            <span>预计 {weights.includes(null) ? '未知' : share + '%'}</span>
                          )}
                        </label>
                      );
                    })}
                  </div>
                </section>
              ))}
              {dirty && (
                <section className="command-detail">
                  <strong>草稿差异 · 当前值 → 拟提交值</strong>
                  <Differences items={plan.modified} />
                  {!!plan.invalid.length && (
                    <Alert
                      type="warning"
                      message="权重须为 0 到 100 的整数，已删除的变体无法提交。"
                    />
                  )}
                </section>
              )}
              <div className="catalog-links">
                {can('APPLY') && (
                  <Button
                    type="primary"
                    disabled={disabled || !dirty || !!plan.invalid.length}
                    onClick={() => void prepare({ action: 'APPLY', changes: plan.changes })}
                  >
                    核对变更
                  </Button>
                )}
                {draft && (
                  <Button
                    disabled={locked}
                    onClick={() => {
                      setDraft(undefined);
                      setConflict(false);
                    }}
                  >
                    放弃草稿
                  </Button>
                )}
                {can('CLEAR') && (
                  <Button
                    danger
                    disabled={
                      locked || dirty || stale || !Object.keys(data.snapshot.overrides).length
                    }
                    onClick={() => void prepare({ action: 'CLEAR' })}
                  >
                    清除全部覆盖
                  </Button>
                )}
                <span className="action-note">
                  当前覆盖项 {Object.keys(data.snapshot.overrides).length}
                </span>
              </div>
            </div>
          </Card>
          <Card title="历史版本">
            <div className="command-detail">
              {!versions.length ? (
                <span>暂无其他版本</span>
              ) : (
                <Select
                  aria-label="历史版本"
                  placeholder="选择历史生效版本"
                  allowClear
                  value={target || undefined}
                  onChange={(v) => setTarget(v ?? '')}
                  disabled={locked}
                  options={versions.map((v) => ({
                    value: v.version,
                    label: `${v.version} · ${new Date(v.effectiveAt).toISOString()}`,
                  }))}
                />
              )}
              {target && !targetAvailable && <span>目标版本已不在当前列表</span>}
              {history.isFetching && <Spin />}
              {targetAvailable && history.isError && (
                <Alert
                  type="warning"
                  message={toApiError(history.error).message}
                  action={<Button onClick={() => void history.refetch()}>重新读取版本</Button>}
                />
              )}
              {selected && (
                <>
                  <RollbackDiff snapshot={data.snapshot} target={selected} />
                  {can('ROLLBACK') && (
                    <div>
                      <Button
                        danger
                        disabled={locked || dirty || stale || history.isFetching}
                        onClick={() =>
                          void prepare({ action: 'ROLLBACK', targetVersion: selected.version })
                        }
                      >
                        回滚到所选版本
                      </Button>
                    </div>
                  )}
                </>
              )}
            </div>
          </Card>
          <Modal
            title={proposal && actionLabel[proposal.intent.action]}
            open={!!proposal}
            onCancel={() => !busy && setProposal(undefined)}
            onOk={submit}
            confirmLoading={busy}
            closable={!busy}
            maskClosable={!busy}
            cancelButtonProps={{ disabled: busy }}
            okText="确认提交"
            okButtonProps={{
              disabled:
                pending ||
                proposal?.version !== data.version ||
                !proposal ||
                !can(proposal.intent.action) ||
                (proposal.intent.action === 'ROLLBACK' && !selected),
            }}
          >
            {proposal && (
              <div className="command-detail">
                <strong>基于版本 {proposal.version}，将生成新版本。</strong>
                {proposal.intent.action === 'APPLY' ? (
                  <Differences items={plan.modified} />
                ) : proposal.intent.action === 'CLEAR' ? (
                  <>
                    <span>
                      将清除以下 {Object.keys(data.snapshot.overrides).length}{' '}
                      项覆盖。全局开关将恢复为{valueText(data.snapshot.staticEnabled)}
                      。接口未提供各层的静态权重，请先核对部署配置。
                    </span>
                    {Object.entries(data.snapshot.overrides).map(([key, value]) => (
                      <div key={key} className="catalog-links">
                        <strong>{key}</strong>
                        <span>将移除的值 {valueText(value)}</span>
                      </div>
                    ))}
                  </>
                ) : (
                  selected && <RollbackDiff snapshot={data.snapshot} target={selected} />
                )}
              </div>
            )}
          </Modal>
        </>
      )}
      {!recent && receiptPanel}
    </div>
  );
}

export default function VersionEditor() {
  return (
    <ScopedPanel>
      {(identity) => <Workspace key={identity.epoch} identity={identity} />}
    </ScopedPanel>
  );
}
