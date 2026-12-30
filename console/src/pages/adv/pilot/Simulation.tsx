import { useState } from 'react';
import { Alert, Button, Input, Radio } from 'antd';
import {
  amount,
  count,
  digest,
  id,
  page,
  runStates,
  time,
  uid,
  validAmount,
  type Row,
} from '../../../api/pilot';
import {
  array,
  bool,
  identifier,
  integer,
  object,
  oneOf,
  requireData,
  validCommandId,
} from '../../../api/contract';
import CursorButtons from '../../../components/CursorButtons';
import { Facts, Loading, Records, Status, Ticket } from './common';
import { label, useData, usePager, type Props } from './state';

function manifest(r: Row, owner: string) {
  requireData(id(r.advertiserId) === owner && r.auction === 'CPC_GSP_FEED_V1');
  const base = {
    snapshotId: uid(r.id),
    version: id(r.version),
    campaignId: id(r.campaignId),
    groupId: id(r.groupId),
    adId: id(r.adId),
    objective: identifier(r.objective),
    audience: digest(r.audience),
    fromMs: count(r.fromMs),
    untilMs: count(r.untilMs),
  };
  return {
    base,
    expires: Number(count(r.expiresMs)),
    rows: {
      计划: base.campaignId,
      组: base.groupId,
      广告: base.adId,
      目录版本: base.version,
      目标: label(base.objective),
      来源: label(identifier(r.frame)),
      回放开始: time(base.fromMs),
      回放结束: time(base.untilMs),
      有效期至: time(r.expiresMs),
      版本依据: (
        <details>
          <summary>核对摘要</summary>模型 {digest(r.model)}
          <br />
          校准 {digest(r.calibration)}
          <br />
          特征 {digest(r.features)}
        </details>
      ),
    },
  };
}
function micro(v: unknown) {
  const n = count(v).padStart(7, '0');
  return n.slice(0, -6) + '.' + n.slice(-6);
}
function report(raw: unknown, sha: string) {
  const r = object(raw),
    mode = oneOf(r.mode, ['RESTRICTED_REPLAY', 'WEIGHTED_SCENARIO']);
  requireData(digest(r.snapshotSha) === sha);
  const f = object(r.forecast),
    i = object(r.intervals);
  function metric(k: string) {
    const range = object(i[k]),
      fmt = k === 'spendMicros' ? micro : count;
    return fmt(f[k]) + '（' + fmt(range.lower) + ' – ' + fmt(range.upper) + '）';
  }
  const flags = array(r.limitations, 24).map((x) => label(identifier(x)));
  const c = r.comparison == null ? null : object(r.comparison);
  requireData(mode !== 'RESTRICTED_REPLAY' || !c);
  const delta = (v: unknown) => {
    requireData(typeof v === 'string' && /^-?\d+$/.test(v));
    return v;
  };
  return (
    <>
      <Alert
        type={c ? 'info' : 'warning'}
        message={
          mode === 'RESTRICTED_REPLAY'
            ? '受限回放，仅代表已记录机会，不能外推总体'
            : '加权场景估计，区间不代表实际增量收益'
        }
        description={flags.join(' · ')}
      />
      <Facts
        rows={{
          抽样人数: integer(r.sampledUnits),
          分层数: integer(r.strata),
          回退条数: integer(r.fallbacks),
          缺失条数: integer(r.missingModels),
          重复抽样: integer(i.repetitions),
          有效日限额: micro(r.calculatedDailyMicros),
          胜出: metric('wins'),
          覆盖人数: metric('reach'),
          点击: metric('clicks'),
          转化: metric('conversions'),
          '消耗（元）': metric('spendMicros'),
        }}
      />
      {c && (
        <Facts
          rows={{
            留出期胜出误差: delta(c.winsError),
            覆盖误差: delta(c.reachError),
            点击误差: delta(c.clicksError),
            转化误差: delta(c.conversionsError),
            '消耗误差（微元）': delta(c.spendErrorMicros),
          }}
        />
      )}
    </>
  );
}
function run(r: Row, owner: string) {
  const m = manifest(object(r.manifest), owner),
    f = object(r.input),
    scenario = object(f.scenario),
    state = oneOf(r.state, runStates);
  requireData(scenario.snapshotId === m.base.snapshotId && scenario.version === m.base.version);
  return {
    id: uid(r.id),
    state,
    expired: bool(r.expired),
    created: time(r.createdMs),
    reason: r.reason == null ? null : identifier(r.reason),
    rows: {
      ...m.rows,
      模拟预算: amount(scenario.daily),
      出价: amount(scenario.bid),
      频控: integer(scenario.cap),
      种子: count(scenario.seed),
    },
    report: state === 'SUCCEEDED' ? report(r.result, digest(f.snapshotSha)) : null,
  };
}
export default function Simulation({ s, open }: Props) {
  const [tab, set] = useState('runs'),
    [key, choose] = useState(''),
    [query, input] = useState('');
  const { cursor, buttons } = usePager(s, tab);
  const inputs = useData(
    s,
    'simulations/inputs',
    (v) => page(v, (r) => manifest(r, s.owner)),
    { cursor, limit: 10 },
    tab === 'inputs',
  );
  const runs = useData(
    s,
    'simulations',
    (v) => page(v, (r) => run(r, s.owner)),
    { cursor, limit: 10 },
    tab === 'runs' && !key,
  );
  const single = useData(
    s,
    'simulations/' + key,
    (v) => {
      const a = run(object(v), s.owner);
      requireData(a.id === key);
      return a;
    },
    undefined,
    !!key,
  );
  const q = tab === 'inputs' ? inputs : key ? single : runs;
  const list = key ? (single.data ? [single.data] : []) : (runs.data?.items ?? []);
  return (
    <>
      <div className="catalog-links">
        <Radio.Group
          value={tab}
          options={[
            { value: 'runs', label: '历史运行' },
            { value: 'inputs', label: '可用快照' },
          ]}
          onChange={(e) => {
            set(e.target.value);
            choose('');
          }}
        />
        <Button onClick={() => void q.refetch()}>刷新</Button>
        <Input
          className="pilot-key"
          aria-label="运行号"
          placeholder="按运行号核对"
          value={query}
          onChange={(e) => input(e.target.value)}
        />
        <Button
          disabled={!validCommandId(query)}
          onClick={() => {
            set('runs');
            choose(query);
            if (key === query) void single.refetch();
          }}
        >
          查看运行
        </Button>
        {key && <Button onClick={() => choose('')}>返回运行列表</Button>}
      </div>
      {q.isError || q.isFetching || !q.data ? (
        <Loading q={q} />
      ) : tab === 'inputs' ? (
        <>
          <Records>
            {inputs.data?.items.map((m) => (
              <Ticket key={m.base.snapshotId} title={'快照 ' + m.base.snapshotId}>
                <Facts rows={m.rows} />
                {s.permissions.run && (
                  <Button
                    type="primary"
                    disabled={Date.now() >= m.expires}
                    onClick={() =>
                      open({
                        title: '启动隔离模拟',
                        summary: { 快照: m.base.snapshotId, ...m.rows },
                        fields: [
                          {
                            name: 'daily',
                            title: '模拟日预算（元）',
                            check: (v) => validAmount(v, true, 1000000n),
                          },
                          {
                            name: 'bid',
                            title: 'CPC 出价（元）',
                            check: (v) => validAmount(v, false, 1000000n),
                          },
                          {
                            name: 'cap',
                            title: '单日频控（1～100）',
                            check: (v) => /^[1-9]\d?$|^100$/.test(v),
                          },
                          {
                            name: 'seed',
                            title: '随机种子',
                            check: (v) =>
                              /^(0|[1-9]\d{0,15})$/.test(v) && Number.isSafeInteger(Number(v)),
                          },
                        ],
                        body: (v) => {
                          requireData(Date.now() < m.expires);
                          return {
                            action: 'START',
                            runId: null,
                            scenario: { ...m.base, ...v, cap: Number(v.cap) },
                          };
                        },
                      })
                    }
                  >
                    启动模拟
                  </Button>
                )}
              </Ticket>
            )) ?? []}
          </Records>
          <CursorButtons label="快照" {...buttons} next={inputs.data?.next} />
        </>
      ) : (
        <>
          <Records>
            {list.map((r) => (
              <Ticket key={r.id} title={'运行 ' + r.id} status={<Status code={r.state} />}>
                <span>
                  {r.created} {r.reason} {r.expired ? '已过有效期，仅供历史核对' : ''}
                </span>
                <Facts rows={r.rows} />
                {r.report}
                <div className="catalog-links">
                  {!key && (
                    <Button
                      onClick={() => {
                        choose(r.id);
                        input(r.id);
                      }}
                    >
                      查看详情
                    </Button>
                  )}
                  {s.permissions.run && !r.expired && ['QUEUED', 'RUNNING'].includes(r.state) && (
                    <Button
                      onClick={() =>
                        open({
                          title: '取消模拟',
                          summary: { 运行号: r.id, 影响: '停止后续计算，保留历史记录' },
                          body: () => ({ action: 'CANCEL', runId: r.id, scenario: null }),
                        })
                      }
                    >
                      取消运行
                    </Button>
                  )}
                </div>
              </Ticket>
            ))}
          </Records>
          {!key && <CursorButtons label="运行" {...buttons} next={runs.data?.next} />}
        </>
      )}
    </>
  );
}
