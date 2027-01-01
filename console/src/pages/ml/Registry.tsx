import { useRef, useState } from 'react';
import { Alert, Button, Card, Empty, Input, Modal, Space, Spin, Tag } from 'antd';
import { features } from '../../config/features';
import { Link, useParams, useSearchParams } from 'react-router-dom';
import { useQuery } from '@tanstack/react-query';
import PageHeader from '../../components/PageHeader';
import ScopedPanel from '../../components/ScopedPanel';
import {
  code,
  detail,
  list,
  path,
  receipt,
  stages,
  type Kind,
  type Command,
  type Row,
} from '../../api/registry';
import { validCommandId } from '../../api/contract';
import { toApiError } from '../../api/errors';
import type { ExposureIdentity } from '../../api/exposure';
import { onExposureRevoked } from '../../exposure/identity';

const storage = 'recsys.registry.pending';
onExposureRevoked(() => {
  try {
    sessionStorage.removeItem(storage);
  } catch {
    /* 禁止写入时仍可查看 */
  }
});
function useDigest() {
  const [params] = useSearchParams();
  const digest = params.get('digest');
  return features.quality && digest && /^[a-f0-9]{64}$/.test(digest) ? digest : null;
}
type Props = { kind: Kind; identity: ExposureIdentity };
const opts = { gcTime: 0, retry: false, refetchOnWindowFocus: false, refetchOnReconnect: false };
export default function Registry({ kind }: { kind: Kind }) {
  const digest = useDigest();
  const { id, version } = useParams();
  try {
    if (id || version) {
      code(id);
      code(version);
    }
  } catch {
    return <Alert type="error" message="版本标识无效" />;
  }
  return (
    <div className="pilot-stack">
      <PageHeader
        title={kind === 'features' ? '特征管理' : '模型管理'}
        description="隔离环境 · 仅核对执行证据，操作不会切换线上流量"
        extra={
          id && <Link to={'/' + kind + (digest ? '?digest=' + digest : '')}>返回版本目录</Link>
        }
      />
      <ScopedPanel>
        {(identity) => (
          <div key={JSON.stringify([identity, kind, id, version, digest])}>
            {id && version ? (
              <Version kind={kind} resource={id} version={version} identity={identity} />
            ) : (
              <Directory kind={kind} identity={identity} />
            )}
          </div>
        )}
      </ScopedPanel>
    </div>
  );
}

function Directory({ kind, identity }: Props) {
  const digest = useDigest();
  const [stack, set] = useState(['']);
  const cursor = stack.at(-1)!;
  const q = useQuery({
    ...opts,
    queryKey: ['registry', kind, identity, cursor, digest],
    queryFn: ({ signal }) => list(kind, cursor, identity, signal, digest ?? undefined),
  });
  if (q.isError)
    return (
      <Alert
        type="warning"
        message={toApiError(q.error).message}
        action={<Button onClick={() => q.refetch()}>重试</Button>}
      />
    );
  if (!q.data) return <Spin />;
  const { rows, next } = q.data;
  return (
    <Card title="版本目录" extra={<Button onClick={() => q.refetch()}>刷新</Button>}>
      <div className="pilot-stack">
        {digest && (
          <div className="command-detail">
            按制品摘要查找 {digest} · 摘要相同不能证明已加载。
            <Link to={'/' + kind}>清除摘要筛选</Link>
          </div>
        )}
        {!rows.length && <Empty description={digest ? '未找到对应的登记制品' : '暂无登记版本'} />}
        {rows.map((r) => (
          <div className="obs-line" key={path(kind, r)}>
            <Link to={path(kind, r) + (digest ? '?digest=' + digest : '')}>
              {r.resource} / {r.version}
            </Link>
            <span>
              {r.strategy} · {r.target}
            </span>
            <Tag>{stages[r.state]}</Tag>
          </div>
        ))}
        <Space wrap>
          <Button disabled={stack.length === 1} onClick={() => set(stack.slice(0, -1))}>
            上一页
          </Button>
          第 {stack.length} 页
          <Button disabled={!next} onClick={() => next && set([...stack, next])}>
            下一页
          </Button>
        </Space>
      </div>
    </Card>
  );
}

function Version({ kind, resource, version, identity }: Props & Pick<Row, 'resource' | 'version'>) {
  const digest = useDigest();
  const [blocked, block] = useState(false);
  const q = useQuery({
    ...opts,
    queryKey: ['version', identity, kind, resource, version],
    queryFn: ({ signal }) => detail(kind, resource, version, identity, signal),
  });
  if (blocked || q.isError)
    return (
      <Alert
        type="warning"
        message={blocked ? '访问权限已变化，请重新进入' : toApiError(q.error).message}
      />
    );
  if (!q.data) return <Spin />;
  const {
    r,
    owner,
    consumers,
    fields,
    artifacts,
    members,
    proof,
    fresh,
    complete,
    command,
    dependency,
  } = q.data;
  return (
    <div className="pilot-stack">
      <Card title={resource + ' / ' + version} extra={<Tag>{stages[r.state]}</Tag>}>
        <div className="command-detail">
          <span>
            策略 {r.strategy} · 目标 {r.target} · 修订 {r.revision}
          </span>
          <span>
            负责人 {owner} · 消费方 {consumers.join('、')}
          </span>
          <span className="mono">清单 {r.digest}</span>
          {digest && (
            <Tag>
              {artifacts.some(
                (a) =>
                  a.name === (kind === 'models' ? 'model' : 'generation') && a.digest === digest,
              )
                ? '制品摘要匹配'
                : '未匹配巡检摘要'}
            </Tag>
          )}
          {features.readiness && kind === 'models' && (
            <Link to="/diagnosis">对照引擎当前就绪与回退</Link>
          )}
          {features.quality && (
            <span>
              预期 {members.length} 个成员 · 收到 {proof?.probes.length ?? 0} 份探针 ·{' '}
              {fresh ? '按本次读取核验' : '未确认时效'}
            </span>
          )}
          {dependency && (
            <>
              <Link to={path('features', dependency)}>
                依赖特征 {dependency.resource} / {dependency.version}
              </Link>
              <span className="mono">{dependency.digest}</span>
            </>
          )}
          <details>
            <summary>制品摘要</summary>
            {artifacts.map((item) => (
              <p key={item.name}>
                {item.name} · {item.digest}
              </p>
            ))}
          </details>
        </div>
      </Card>
      <Card title="成员与证据">
        <div className="command-detail">
          <Alert
            type={complete ? 'info' : 'warning'}
            message={
              !proof
                ? '等待核验记录'
                : !fresh
                  ? '证据过期或已撤回'
                  : complete
                    ? '成员齐全，提交时将重新核验'
                    : '核验未通过，禁止推进'
            }
          />
          {proof && (
            <>
              <span>
                {stages[proof.action]} · 修订 {proof.revision} · 批准单 {proof.approvalRef}
              </span>
              <span>
                样本 {proof.samples} · 差异 {proof.mismatches} · 兼容{' '}
                {proof.compatible ? '通过' : '失败'} · 保护指标 {proof.guardrails ? '通过' : '失败'}
              </span>
              {proof.previous && <span>当前对照摘要 {proof.previous}</span>}
            </>
          )}
          {members.map((member) => {
            const p = proof?.probes.find((x) => x.member === member);
            return (
              <div className="obs-line" key={member}>
                <strong>{member}</strong>
                {p ? (
                  <span>
                    清单 {p.loaded === r.digest ? '一致' : '不符'} · 推理{' '}
                    {p.inference ? '通过' : '失败'} · 延迟 {p.latency ? '通过' : '失败'} · 容量{' '}
                    {p.capacity ? '通过' : '失败'} · {p.traffic ? '已命中' : '未命中'}
                  </span>
                ) : (
                  <Tag color="warning">缺少探针</Tag>
                )}
              </div>
            );
          })}
          <Actions
            kind={kind}
            identity={identity}
            row={r}
            command={
              digest &&
              !artifacts.some(
                (a) =>
                  a.name === (kind === 'models' ? 'model' : 'generation') && a.digest === digest,
              )
                ? null
                : command
            }
            revoke={() => block(true)}
            refresh={() => q.refetch()}
          />
        </div>
      </Card>
      <Card title={'特征顺序 · ' + fields.length + ' 维'}>
        <div className="command-detail">
          {fields.map((f, i) => (
            <details key={f.code}>
              <summary>
                {i + 1} · {f.code} · {f.type}
              </summary>
              <p>
                {f.entity} · {f.source} / {f.calculation} · {f.sensitivity}
              </p>
              <p>
                缺省 {f.fallback} · 容差 {f.tolerance} · 依赖 {f.dependencies.join('、') || '无'}
              </p>
              <p>
                窗口 {f.window} ms · 刷新 {f.refresh} ms · 有效期 {f.ttl} ms
              </p>
            </details>
          ))}
        </div>
      </Card>
    </div>
  );
}

function Actions({
  kind,
  identity,
  row,
  command,
  revoke,
  refresh,
}: Props & { row: Row; command: Command | null; revoke: () => void; refresh: () => void }) {
  const { resource, version } = row;
  const key = JSON.stringify([identity.scope, kind, resource, version]);
  const saved = useQuery({
    ...opts,
    queryKey: ['registry-slot', identity, key],
    queryFn: async () => {
      const slot = Array.from(
        new Uint8Array(await crypto.subtle.digest('SHA-256', new TextEncoder().encode(key))),
      ).join('-');
      const pending = JSON.parse(sessionStorage.getItem(storage) ?? '{}')[slot];
      return { slot, id: validCommandId(pending) ? pending : '' };
    },
  });
  const [confirm, set] = useState<Command | null>(null);
  const [typed, type] = useState('');
  const [pending, save] = useState<string>();
  const [message, show] = useState('');
  const [busy, setBusy] = useState(false);
  const running = useRef(false);
  const id = pending ?? saved.data?.id ?? '';
  async function execute(intent?: Command) {
    if (running.current || !saved.data) return;
    running.current = true;
    setBusy(true);
    set(null);
    show('');
    const uuid = intent ? crypto.randomUUID() : id || typed.trim();
    const remember = (value: string) => {
      const entries = JSON.parse(sessionStorage.getItem(storage) ?? '{}');
      entries[saved.data.slot] = value;
      sessionStorage.setItem(storage, JSON.stringify(entries));
      save(value);
    };
    try {
      if (intent) remember(uuid);
      type(uuid);
      let result: string;
      try {
        result = await receipt(kind, uuid, identity, resource, version, intent);
      } catch (err) {
        const status = toApiError(err).status;
        if (!intent || status === 401 || status === 403) throw err;
        if (status === 409 || status === 400) {
          remember('');
          show('命令被拒绝，请核对最新修订与证据');
          refresh();
          return;
        }
        result = await receipt(kind, uuid, identity, resource, version);
      }
      remember('');
      show('回执已核对 · ' + result);
      refresh();
    } catch (err) {
      const status = toApiError(err).status;
      if (status === 401 || status === 403) revoke();
      else show('尚未核对结果，请以原命令号重查');
    } finally {
      running.current = false;
      setBusy(false);
    }
  }
  return (
    <>
      {saved.isError && <Alert type="warning" message="无法保存命令号，写入已禁用" />}
      <Space wrap>
        {command && (
          <Button
            type="primary"
            disabled={!saved.data || !!id || busy}
            onClick={() => set(command)}
          >
            核对阶段 · {stages[command.action]}
          </Button>
        )}
        <Input
          aria-label="命令号"
          placeholder="输入原命令号"
          disabled={!!id || busy}
          value={id || typed}
          onChange={(e) => type(e.target.value)}
        />
        <Button
          disabled={!saved.data || !validCommandId(id || typed.trim())}
          loading={busy}
          onClick={() => execute()}
        >
          重查回执
        </Button>
      </Space>
      {id && <span>待核对命令 {id}</span>}
      {message && <span role="status">{message}</span>}
      <Modal
        title="确认阶段记录"
        open={!!confirm && confirm === command}
        onCancel={() => set(null)}
        okText="确认记录"
        onOk={() => execute(confirm!)}
      >
        {confirm && (
          <>
            <p>
              {resource} / {version} · 修订 {confirm.expectedVersion} · {stages[row.state]} →{' '}
              {stages[confirm.action]}
            </p>
            <p>
              策略与目标 {confirm.scopeRef} · 批准单 {confirm.approvalRef}
            </p>
            <p>仅更新隔离登记状态。命令完成后保留回执。</p>
          </>
        )}
      </Modal>
    </>
  );
}
