import { useSessionValue } from '../../hooks/useSessionValue';
import { useState, useRef } from 'react';
import { useQuery } from '@tanstack/react-query';
import { Link, useLocation } from 'react-router-dom';
import { Alert, Button, Card, Empty, Input, Select, Space, Spin, Table, Tag } from 'antd';
import ScopedPanel from '../../components/ScopedPanel';
import PageHeader from '../../components/PageHeader';
import { features } from '../../config/features';
import { scopedGet } from '../../api/scoped';
import { requireData } from '../../api/contract';
import { toApiError } from '../../api/errors';
import type { ExposureIdentity } from '../../api/exposure';
import {
  base,
  inspect,
  execute,
  validatePreview,
  type Domain,
  type State,
  type Sample,
  type Config,
  type Preview,
  type Receipt,
} from '../../api/operations';
import './operations.css';

const labels: Config = {
  hot: '热度权重',
  rank: '排序',
  rerank: '重排',
  kind: '规则',
  replacement: '目标词',
  word: '原词',
  weighted: '加权',
  novelty: '新颖优先',
  none: '保持顺序',
  diversity: '类目优先去重',
  synonym: '同义扩展',
  correction: '纠错',
  manual: '人工替换',
};
const metrics = [
  ['coverage', '覆盖率', '返回物料数 / 当期可投数'],
  ['diversity', '类目多样性', '不同类目数 / 返回数'],
  ['novelty', '新颖性', '历史热度概率的负对数均值（比特）'],
  ['repeat', '重复率', '同用户前七日已见数 / 返回数'],
  ['tail', '长尾占比', '冻结热度概率 ≤ 10% 的条目 / 返回数'],
];
function Result({ p, size }: { p: Preview; size: number }) {
  return (
    <Card title="同批预览" extra={<Tag>{p.batch}</Tag>}>
      <div className="op-grid">
        {[p.before, p.after].map((side, i) => (
          <div key={i}>
            <strong>{i ? '目标配置' : '当前版本 ' + p.version}</strong>
            {side.parsed && <p>解析词项 · {side.parsed}</p>}
            <p>{side.ids.map((id) => '#' + id).join(' → ') || '未命中'}</p>
          </div>
        ))}
      </div>
      <p>冻结目录 {size} 项 · 取前 3 项 · 计算版本 v1 · 单窗口描述统计，不能据此放量</p>
      <Table
        size="small"
        rowKey={(r) => r[0]}
        pagination={false}
        scroll={{ x: 560 }}
        dataSource={metrics}
        columns={[
          { title: '指标', dataIndex: 1 },
          ...[p.before, p.after].map((side, i) => ({
            title: i ? '目标' : '当前',
            render: (_: unknown, [k]: string[]) =>
              side.metrics[k] === undefined
                ? '无样本'
                : k === 'novelty'
                  ? side.metrics[k].toFixed(2)
                  : (side.metrics[k] * 100).toFixed(1) + '%',
          })),
          { title: '计算依据', dataIndex: 2 },
        ]}
      />
    </Card>
  );
}
type Context = { identity: ExposureIdentity; domain: Domain; quality: boolean };
function Editor({
  data,
  identity,
  domain,
  quality,
  refresh,
}: { data: State; refresh: () => void } & Context) {
  const search = domain === 'search-rules';
  const version = data.versions[0]?.version ?? '0';
  const [draft, setDraft] = useState<Config>(() =>
    search
      ? {
          word: data.terms?.[0]?.word ?? '',
          kind: 'synonym',
          replacement: data.dictionary?.[0] ?? '',
          ...data.config,
        }
      : data.config,
  );
  const [target, setTarget] = useState<string>();
  const [reason, setReason] = useState('');
  const [preview, setPreview] = useState<Preview>();
  const [error, setError] = useState('');
  const [unknown, setUnknown] = useSessionValue<string>(
    'operations:' + domain + ':' + data.scene,
    '',
  );
  const [busy, setBusy] = useState(false);
  const lock = useRef(false);
  const [blocked, setBlocked] = useState(false);
  const changed = Object.keys({ ...data.config, ...draft }).some(
    (k) => data.config[k] !== draft[k],
  );
  const writable = !quality && features.operationWrites && data.writable === true;
  const { scene, batch } = data;
  function change(k: string, v: string) {
    setTarget(undefined);
    setDraft({ ...draft, [k]: v });
    setPreview(undefined);
  }
  function select(k: string, values: string[]) {
    return (
      <label>
        {labels[k]}
        <Select
          aria-label={labels[k]}
          disabled={busy || !!unknown}
          value={draft[k]}
          onChange={(v) => change(k, v)}
          options={values.map((value) => ({ value, label: labels[value] ?? value }))}
        />
      </label>
    );
  }
  async function run(action: 'preview' | 'commit' | 'check') {
    if (lock.current) return;
    lock.current = true;
    setBusy(true);
    setError('');
    const id = action === 'commit' ? crypto.randomUUID() : unknown;
    try {
      const body = { scene, batch, expectedVersion: version, config: draft, target, reason };
      if (action === 'preview') {
        setPreview(undefined);
        const result = (await execute(identity, domain, body)) as Preview;
        setPreview(validatePreview(result, batch, version));
      } else {
        const receipt = (
          action === 'check'
            ? await scopedGet(base + domain + '/commands/' + id, identity, undefined, { scene })
            : await execute(identity, domain, { ...body, proof: preview?.proof }, id)
        ) as Receipt;
        requireData(
          receipt.commandId === id &&
            receipt.resourceId === scene &&
            receipt.domain === domain &&
            receipt.state === 'SUCCEEDED',
        );
        setUnknown('');
        setPreview(undefined);
        refresh();
      }
    } catch (e) {
      const { status, message } = toApiError(e);
      if (status === 403 || status === 401) {
        setBlocked(true);
        return;
      }
      if (action === 'commit' && ![400, 409, 413].includes(status ?? 0)) setUnknown(id);
      setError(status === 409 ? '版本或批次已变化，请重读后重新预览' : message);
      if (status === 409) setPreview(undefined);
    } finally {
      setBusy(false);
      lock.current = false;
    }
  }
  if (blocked) return <Alert type="error" message="权限已失效，原数据已隐藏" />;
  const versions = [
    ...data.versions,
    {
      version: '0',
      config: search ? {} : { hot: '100', rank: 'weighted', rerank: 'none' },
      batch: '基线',
      time: '',
    },
  ];
  return (
    <>
      <Card size="small" title="演练引擎回读">
        {data.adoptedVersion === version && data.execution ? (
          <span>
            实际采用 v{data.adoptedVersion} ·{' '}
            {data.execution.ids.map((id) => '#' + id).join(' → ') || '未命中'}
          </span>
        ) : (
          <span>版本不同步，实际采用待核验</span>
        )}
      </Card>
      {search && (
        <Card title="检索词表现" size="small">
          <p>按成功检索量排序 · 只含批准且完成至少 5 次的词 · 点击按有点击的请求计</p>
          <Table
            size="small"
            rowKey="word"
            pagination={{ pageSize: 5 }}
            scroll={{ x: 530 }}
            dataSource={data.terms}
            columns={[
              {
                title: '词项',
                dataIndex: 'word',
                render: (word) => (
                  <Button
                    type="link"
                    disabled={busy || !!unknown}
                    onClick={() => change('word', word)}
                  >
                    {word}
                  </Button>
                ),
              },
              { title: '完成', dataIndex: 'completed' },
              {
                title: '零结果',
                dataIndex: 'zero',
                sorter: (a, b) => Number(a.zero) - Number(b.zero),
              },
              {
                title: '点击率',
                render: (_, r) =>
                  ((100 * Number(r.clicked)) / Number(r.completed)).toFixed(1) + '%',
                sorter: (a, b) =>
                  Number(a.clicked) / Number(a.completed) - Number(b.clicked) / Number(b.completed),
              },
              { title: '超时', dataIndex: 'timeouts' },
            ]}
          />
        </Card>
      )}
      <Card
        title={quality ? '选择对照版本' : search ? '规则草稿' : '策略配置'}
        extra={<Tag color="blue">当前 v{version}</Tag>}
      >
        <Space direction="vertical" className="op-full">
          <div className="op-grid">
            {versions.map((v) => (
              <Button
                key={v.version}
                disabled={busy || !!unknown || v.version === version}
                type={target === v.version ? 'primary' : 'default'}
                onClick={() => {
                  setTarget(v.version);
                  setDraft(v.config);
                  setPreview(undefined);
                }}
              >
                v{v.version} · {v.time ? new Date(v.time).toISOString().slice(0, 10) : '初始配置'}
              </Button>
            ))}
          </div>
          {!quality && (
            <div className="op-grid">
              {search ? (
                <>
                  {select('word', data.terms?.map((t) => t.word) ?? [])}
                  {select('kind', ['synonym', 'correction', 'manual'])}
                  {select('replacement', data.dictionary ?? [])}
                </>
              ) : (
                <>
                  {select(
                    'hot',
                    Array.from({ length: 101 }, (_, i) => String(i)),
                  )}
                  {select('rank', ['weighted', 'novelty'])}
                  {select('rerank', ['none', 'diversity'])}
                </>
              )}
            </div>
          )}
          {!search && (
            <span>
              热度 {draft.hot}% · 兴趣标签 {100 - Number(draft.hot)}%
            </span>
          )}
          {Object.keys({ ...data.config, ...draft }).map((k) => (
            <span key={k}>
              {labels[k]} · {labels[data.config[k]] ?? data.config[k] ?? '无'} →{' '}
              {labels[draft[k]] ?? draft[k] ?? '无'}
            </span>
          ))}
          {writable && (
            <Input
              maxLength={120}
              placeholder="变更原因（发布前填写）"
              aria-label="变更原因"
              value={reason}
              disabled={busy || !!unknown}
              onChange={(e) => {
                setReason(e.target.value);
                setPreview(undefined);
              }}
            />
          )}
          <Space wrap>
            <Button
              type="primary"
              loading={busy}
              disabled={!!unknown || !data.size || (search && !data.terms?.length)}
              onClick={() => run('preview')}
            >
              冻结样本预览
            </Button>
            <Button disabled={busy || !!unknown} onClick={refresh}>
              重读版本
            </Button>
          </Space>
          {search && draft.word && (
            <Link to="/query" state={{ parseDraft: draft.word }}>
              查看「{draft.word}」的解析
            </Link>
          )}
          {error && <Alert message={error} type="warning" />}
          {unknown && (
            <Alert
              type="warning"
              message={'结果待核对 · ' + unknown}
              action={
                <Button loading={busy} onClick={() => run('check')}>
                  原号回查
                </Button>
              }
            />
          )}
        </Space>
      </Card>
      {preview && (
        <>
          <Result p={preview} size={data.size} />
          {writable && changed && reason.trim() && !unknown && (
            <Button danger loading={busy} onClick={() => run('commit')}>
              确认{target ? '回滚至 v' + target : '发布'} · {scene} · 基于 v{version} 生成新版本
            </Button>
          )}
        </>
      )}
      {!quality && (
        <Card title="本人最近回执" size="small">
          {data.recent.length
            ? data.recent.map((r) => (
                <p key={r.commandId}>
                  已发布 v{r.version} · {r.commandId}
                </p>
              ))
            : '暂无命令'}
        </Card>
      )}
    </>
  );
}
function Workspace(ctx: Context) {
  const { identity, domain, quality } = ctx;
  const [picked, pick] = useState('');
  const samples = useQuery({
    queryKey: ['operation-samples', identity, domain],
    queryFn: async ({ signal }) =>
      (await scopedGet(base + 'samples', identity, signal, { domain })) as Sample[],
    gcTime: 0,
    retry: false,
  });
  const sample = samples.data?.find((s) => s.batch === picked) ?? samples.data?.[0];
  const query = useQuery({
    queryKey: ['operations', identity, domain, sample],
    enabled: !!sample,
    queryFn: ({ signal }) => inspect(identity, domain, sample!, signal),
    retry: false,
    gcTime: 0,
    refetchOnWindowFocus: false,
  });
  const error = samples.error ?? query.error;
  return (
    <div className="obs-page op-page">
      <PageHeader
        title={quality ? '推荐效果分析' : domain === 'strategies' ? '推荐策略管理' : '搜索运营'}
        description="隔离演练 · 发布仅更新本场景演练版本，不改变在线流量。"
        extra={
          <Link
            to={
              quality
                ? '/strategies'
                : domain === 'strategies'
                  ? '/recommendation-quality'
                  : '/query'
            }
          >
            {quality ? '策略管理' : domain === 'strategies' ? '查看效果' : 'Query 理解'}
          </Link>
        }
      />
      {samples.isPending ? (
        <Spin />
      ) : samples.isError ? (
        <Alert type="error" message={toApiError(samples.error).message} />
      ) : !sample ? (
        <Empty description="暂无授权批次" />
      ) : (
        <>
          <label>
            场景与数据截止时间（UTC）
            <Select
              className="op-full"
              aria-label="场景与数据截止时间"
              value={sample.batch}
              onChange={pick}
              options={samples.data?.map((s) => ({
                value: s.batch,
                label:
                  s.scene + ' · ' + new Date(s.time).toISOString().slice(0, 10) + ' · ' + s.batch,
              }))}
            />
          </label>
          {error ? (
            <Alert
              type="error"
              message={toApiError(error).message}
              action={<Button onClick={() => query.refetch()}>重试</Button>}
            />
          ) : query.isFetching || !query.data ? (
            <Spin />
          ) : (
            <Editor
              key={sample.batch + query.dataUpdatedAt}
              {...ctx}
              data={query.data}
              refresh={() => void query.refetch()}
            />
          )}
        </>
      )}
    </div>
  );
}
export default function Operations() {
  const path = useLocation().pathname;
  return (
    <ScopedPanel>
      {(identity) => (
        <Workspace
          key={identity.epoch + path}
          identity={identity}
          domain={path === '/search-ops' ? 'search-rules' : 'strategies'}
          quality={path === '/recommendation-quality'}
        />
      )}
    </ScopedPanel>
  );
}
