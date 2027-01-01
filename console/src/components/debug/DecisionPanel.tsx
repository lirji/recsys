import { useEffect, useRef, useState } from 'react';
import { Alert, Button, Card, Select, Space, Tag } from 'antd';
import { useQuery } from '@tanstack/react-query';
import {
  capabilities,
  choices,
  decision,
  result,
  strategy,
  type Compare,
  type Option,
} from '../../api/decisions';
import type { ExposureIdentity } from '../../api/exposure';
import { toApiError } from '../../api/errors';
import PageHeader from '../PageHeader';
import ScopedPanel from '../ScopedPanel';

const pages: Record<string, [Option['mode'], string, string]> = {
  '/recommend': ['NATURAL', 'feed', '推荐诊断'],
  '/search': ['NATURAL', 'search', '搜索诊断'],
  '/search-ads': ['ADS', 'search', '搜索广告诊断'],
  '/feed': ['FEED', 'feed', '混排位置诊断'],
  '/strategy-lab': ['RANK', 'feed', '排序策略对照'],
  '/recall-lab': ['RECALL', 'feed', '召回通道对照'],
};
const labels: Record<string, string> = {
  'v1/none': '规则排序',
  'v1/diversity': '规则排序 + 类目打散',
  'v1/mmr': '规则排序 + MMR',
  'v1/dpp': '规则排序 + DPP',
  'onnx/none': 'ONNX 排序',
  'onnx/diversity': 'ONNX 排序 + 类目打散',
  'onnx/mmr': 'ONNX 排序 + MMR',
  'onnx/dpp': 'ONNX 排序 + DPP',
  none: '未完成',
  I2I: 'ItemCF',
  SWING: 'Swing',
  'single-cpc': '单广告位 CPC',
  'positions-only': '固定广告位次',
};
const reasons: Record<string, string> = {
  DEADLINE: '计算超时，请稍后重试。',
  CAPACITY: '计算资源已占满，请稍后重试。',
  COMPUTE_FAILED: '本方案计算失败，请检查输入和模型。',
  MISSING_INDEX: '缺少召回索引。',
  INVALID_INDEX: '召回索引数据异常。',
};
const states = {
  OK: '完成',
  EMPTY: '无候选',
  FALLBACK: '已回退',
  UNAVAILABLE: '依赖不可用',
  TIMEOUT: '超时',
  REJECTED: '未受理',
  UNSUPPORTED: '暂不支持',
};

type Batch = ReturnType<typeof result>;
function Output({ batch }: { batch: Batch }) {
  return (
    <div className="pilot-stack">
      <div className="action-note">
        批次 {batch.batchId} · {new Date(batch.observedAt).toLocaleString()}
      </div>
      {batch.sides.map((side, i) => (
        <Card
          key={side.requested}
          title={'方案 ' + (i + 1)}
          extra={<Tag>{states[side.status]}</Tag>}
        >
          <p>
            请求 {labels[side.requested] ?? side.requested} · 实际执行{' '}
            {labels[side.served] ?? side.served}
          </p>
          {side.artifact && <p>模型版本 {side.artifact}</p>}
          {side.reason && <p>{reasons[side.reason] ?? '本方案未完成，请检查诊断配置。'}</p>}
          <div className="action-note">
            {side.stages.map((s) => s.name + ' ' + s.ms.toFixed(2) + ' ms').join(' · ')}
          </div>
          {side.items.map((item, k) => (
            <div className="obs-line" key={item.ref}>
              <span>
                第 {k + 1} 位 · {item.ad ? '模拟广告 ' : '物品 #'}
                {item.ref}
              </span>
            </div>
          ))}
        </Card>
      ))}
      {batch.sides.length === 2 && (
        <Alert
          type={batch.comparison ? 'info' : 'warning'}
          showIcon
          message={batch.comparison || '本批结果不可比较，未计算差异。'}
        />
      )}
    </div>
  );
}

function Session({ identity, path }: { identity: ExposureIdentity; path: string }) {
  const [mode, scene] = pages[path];
  const [fixture, setFixture] = useState<string>();
  const [first, setFirst] = useState(0),
    [second, setSecond] = useState(1);
  const [batch, setBatch] = useState<Batch>();
  const [history, setHistory] = useState<{ id: string; request: Compare }[]>([]);
  const [message, setMessage] = useState('');
  const [pending, setPending] = useState(false);
  const inflight = useRef<AbortController | null>(null);
  useEffect(() => () => inflight.current?.abort(), []);
  const query = useQuery({
    queryKey: ['diagnostic-options', identity, path],
    retry: false,
    gcTime: 0,
    staleTime: Infinity,
    queryFn: async ({ signal }) =>
      capabilities(await decision(identity, 'capabilities', {}, signal)),
  });
  const options = query.data?.options.filter((o) => o.mode === mode && o.scene === scene) ?? [];
  const option = options.find((o) => o.fixtureRef === fixture);
  const sides = option ? choices(option) : [];
  const pair = mode === 'RANK' || mode === 'RECALL';
  const selected = pair ? [sides[first], sides[second]] : [sides[first]];
  const valid =
    selected.every(Boolean) &&
    (!pair || first !== second) &&
    (mode !== 'RANK' ||
      (selected[0] &&
        selected[1] &&
        'rank' in selected[0] &&
        'rank' in selected[1] &&
        (selected[0].rank === selected[1].rank || selected[0].rerank === selected[1].rerank)));
  function reset() {
    inflight.current?.abort();
    inflight.current = null;
    setPending(false);
    setBatch(undefined);
    setMessage('');
  }
  async function run(previous?: { id: string; request: Compare }) {
    if (inflight.current || !query.data || (!previous && (!option || !valid))) return;
    const request = previous?.request ?? {
      mode,
      scene,
      fixtureRef: option!.fixtureRef,
      revision: query.data.revision,
      size: 3,
      sides: selected,
    };
    const controller = new AbortController();
    inflight.current = controller;
    setPending(true);
    setBatch(undefined);
    setMessage('');
    try {
      const value = await decision(
        identity,
        previous ? 'history' : 'compare',
        previous ? { batchId: previous.id } : request,
        controller.signal,
      );
      if (controller.signal.aborted || inflight.current !== controller) return;
      const output = result(value, request, previous?.id);
      setBatch(output);
      if (!previous) setHistory((old) => [{ id: output.batchId, request }, ...old].slice(0, 10));
    } catch (error) {
      if (controller.signal.aborted || inflight.current !== controller) return;
      const problem = toApiError(error);
      if (problem.status === 403 || problem.status === 409) {
        setFixture(undefined);
        setHistory([]);
        setMessage(
          problem.status === 409 ? '授权清单已更新，请重新选择。' : '当前身份无权查看该批次。',
        );
        void query.refetch();
      } else if (previous && problem.status === 404) {
        setHistory((old) => old.filter((h) => h.id !== previous.id));
        setMessage('历史已不可用');
      } else setMessage(problem.message);
    } finally {
      if (inflight.current === controller) {
        inflight.current = null;
        setPending(false);
      }
    }
  }
  if (query.isError)
    return (
      <Alert
        type="warning"
        message="无法读取授权清单"
        action={<Button onClick={() => query.refetch()}>重新读取</Button>}
      />
    );
  if (query.isFetching) return <span role="status">正在核对诊断权限…</span>;
  if (!options.length) return <Alert type="info" message="当前身份没有该场景的可用方案。" />;
  return (
    <>
      <Card title="合成样本" extra={<Tag>仅供诊断</Tag>}>
        <Space direction="vertical" size="middle">
          <Space wrap>
            <Select
              aria-label="选择样本"
              placeholder="选择样本"
              value={fixture}
              options={options.map((o) => ({ value: o.fixtureRef, label: o.fixtureRef }))}
              onChange={(value) => {
                reset();
                setFixture(value);
                setFirst(0);
                setSecond(1);
              }}
            />
            {option &&
              [first, ...(pair ? [second] : [])].map((index, i) => (
                <Select
                  key={i}
                  aria-label={'方案 ' + (i + 1)}
                  value={index}
                  options={sides.map((s, k) => ({
                    value: k,
                    label: labels[strategy(s)] ?? strategy(s),
                  }))}
                  onChange={(k) => {
                    reset();
                    (i ? setSecond : setFirst)(k);
                  }}
                />
              ))}
            <Button type="primary" disabled={!valid} loading={pending} onClick={() => run()}>
              {pair ? '对照两种方案' : '开始试算'}
            </Button>
          </Space>
          {option && !valid && <span>请选择仅一项策略不同的两个方案。</span>}
          {history.length > 0 && (
            <Space wrap>
              {history.map((h) => (
                <Button disabled={pending} key={h.id} onClick={() => run(h)}>
                  回看批次 · {h.id.slice(0, 8)}
                </Button>
              ))}
            </Space>
          )}
        </Space>
      </Card>
      {message && <Alert showIcon type="warning" message={message} />}
      {batch && <Output batch={batch} />}
    </>
  );
}

export default function DecisionPanel({ path }: { path: string }) {
  const [mode, , title] = pages[path];
  return (
    <div className="pilot-stack">
      <PageHeader
        title={title}
        description={
          mode === 'FEED'
            ? '仅验证模拟广告在自然结果中的位置，不会投放或计费。'
            : mode === 'ADS'
              ? '仅回放单广告位 CPC 竞价，不会投放或计费。'
              : '使用固定合成样本，展示前 3 项。结果仅在当前会话内可回看。'
        }
      />
      <ScopedPanel>
        {(identity) => (
          <Session key={JSON.stringify([path, identity])} identity={identity} path={path} />
        )}
      </ScopedPanel>
    </div>
  );
}
