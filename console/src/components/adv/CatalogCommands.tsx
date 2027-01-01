import { useState, useSyncExternalStore } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { Alert, Button, Drawer, Input, Select, Spin, Tag, Typography } from 'antd';
import { validCommandId } from '../../api/contract';
import { toApiError } from '../../api/errors';
import { getCatalogCommand, type CatalogCommand } from '../../api/catalogCommands';
import {
  acknowledgeCatalog,
  recentCatalogWrites,
  subscribeCatalogWrites,
} from '../../api/catalogWrites';
import type { ExposureIdentity } from '../../api/exposure';
import RecentCommands from '../RecentCommands';
import CursorButtons from '../CursorButtons';
import ScopedPanel from '../ScopedPanel';

const receiptLabels = {
  sending: '提交中',
  unknown: '结果待核对',
  confirmed: '已确认',
  refused: '未通过',
};
const progressLabels = {
  READY: '待处理',
  RUNNING: '处理中',
  SENDING: '发送中',
  PAUSED: '已暂停',
  APPLIED: '已应用',
  PUBLISHED: '已发布',
};
const commandLabels = {
  COMPLETED: '命令已完成',
  REJECTED: '命令已拒绝',
  PAUSED: '命令已暂停',
  ADMITTED: '已接收',
  RUNNING: '处理中',
};

export default function CatalogCommands({ owner }: { owner?: string }) {
  const [open, setOpen] = useState(false);
  const receipts = useSyncExternalStore(subscribeCatalogWrites, recentCatalogWrites).filter(
    (r) => r.owner === owner,
  );
  const latest = receipts[0];
  return (
    <div className="catalog-links">
      <Button onClick={() => setOpen(true)}>{owner ? '查询目录命令' : '查询开户命令'}</Button>
      {latest && (
        <span role="status" className="action-note">
          {latest.action} · {receiptLabels[latest.state]}
          <Typography.Text copyable className="mono">
            {latest.id}
          </Typography.Text>
          {latest.state === 'unknown' && '请保留原号并先核对结果。关闭页面后本地回执会丢失。'}
        </span>
      )}
      <Drawer
        title={owner ? '目录命令' : '当前操作者的开户命令'}
        open={open}
        onClose={() => setOpen(false)}
        width="min(100%, var(--editor-width))"
        destroyOnHidden
      >
        {open && (
          <ScopedPanel role="ADVERTISER">
            {(identity) => (
              <CommandReader
                key={identity.epoch}
                identity={identity}
                owner={owner}
                receipts={receipts}
              />
            )}
          </ScopedPanel>
        )}
      </Drawer>
    </div>
  );
}

type Search = { id: string; steps: string[]; events: string[] };
function CommandReader({
  owner,
  identity,
  receipts,
}: {
  owner?: string;
  identity: ExposureIdentity;
  receipts: ReturnType<typeof recentCatalogWrites>;
}) {
  const client = useQueryClient();
  const [input, setInput] = useState(receipts[0]?.id ?? '');
  const [search, setSearch] = useState<Search | null>(null);
  const id = input.trim().toLowerCase();
  const active = search && search.id === id ? search : null;
  const step = active?.steps[active.steps.length - 1];
  const event = active?.events[active.events.length - 1];
  const query = useQuery({
    queryKey: ['catalog-command', identity, owner, active?.id, step, event],
    queryFn: ({ signal }) => getCatalogCommand(owner, id, identity, signal, step, event),
    enabled: !!active,
    retry: false,
    gcTime: 0,
    refetchOnWindowFocus: false,
    refetchOnReconnect: false,
  });
  const change = (value: string) => {
    setInput(value);
    setSearch(null);
  };
  const result = active && query.isSuccess && !query.isFetching ? query.data : null;
  const { status: queryStatus, message: publicMessage } = toApiError(query.error);
  const unresolved = receipts.some((r) => r.id === id && r.state === 'unknown');
  const submit = () => {
    if (!validCommandId(id) || query.isFetching) return;
    if (active && !step && !event) void query.refetch();
    else setSearch({ id, steps: [], events: [] });
  };
  return (
    <div className="obs-page command-detail">
      <RecentCommands
        identity={identity}
        path={
          owner
            ? '/api/advertiser/' + owner + '/catalog-commands'
            : '/api/advertiser/catalog-commands'
        }
        select={change}
      />
      {owner && <strong>广告主 #{owner}</strong>}
      {receipts.length > 0 && (
        <Select
          aria-label="本标签页回执"
          placeholder="选择本标签页回执"
          value={receipts.find((r) => r.id === id)?.id}
          options={receipts.map((r) => ({
            value: r.id,
            label: `${r.action} · ${receiptLabels[r.state]} · ${r.id.slice(0, 8)}`,
          }))}
          onChange={change}
        />
      )}
      <div className="action-note">
        <label htmlFor="catalog-command-id">原命令号（UUID）</label>
        <Input
          id="catalog-command-id"
          value={input}
          onChange={(e) => change(e.target.value)}
          maxLength={64}
          onPressEnter={submit}
          autoComplete="off"
          allowClear
        />
        {input && !validCommandId(id) && <span role="alert">请输入完整的 36 位命令号</span>}
      </div>
      <div className="catalog-links">
        <Button type="primary" onClick={submit} disabled={!validCommandId(id) || query.isFetching}>
          按原号查询
        </Button>
        {active && (step || event) && (
          <Button onClick={() => void query.refetch()} disabled={query.isFetching}>
            刷新当前批次
          </Button>
        )}
      </div>
      {query.isFetching && <Spin aria-label="正在核对" />}
      {active && query.isError && (
        <Alert
          type="warning"
          showIcon
          message={queryStatus === 404 ? '当前范围未查到该命令' : publicMessage}
          description="未查到或读取失败均不能证明未执行，请保留原号。"
        />
      )}
      {active && result && (
        <>
          <CommandSummary result={result} root={!owner} />
          {unresolved &&
            ((result.state === 'COMPLETED' && result.hasResult) || result.state === 'REJECTED') && (
              <Button
                onClick={() => {
                  acknowledgeCatalog(owner, result);
                  void client.invalidateQueries({
                    predicate: ({ queryKey }) =>
                      ['ad', 'ads', 'advertiser', 'advertisers', 'bidwords', 'creatives'].includes(
                        String(queryKey[0]),
                      ),
                  });
                }}
              >
                已核对结果，刷新业务数据
              </Button>
            )}
          <section className="command-detail">
            <h3>处理步骤</h3>
            {result.steps.items.map((s) => (
              <div key={s.shardId + ':' + s.key} className="catalog-links">
                <Tag color={s.state === 'PAUSED' ? 'warning' : undefined}>
                  {progressLabels[s.state]}
                </Tag>
                <strong>{s.stepId}</strong>库 {s.shardId} · 第 {s.round} 轮 · 尝试 {s.attempts} 次{' '}
                {s.errorType}
              </div>
            ))}
            {!result.steps.items.length && <span>本批没有步骤</span>}
            <CursorButtons
              label="步骤"
              stack={active.steps}
              next={result.steps.nextCursor}
              onChange={(steps) => setSearch({ ...active, steps })}
            />
          </section>
          <section className="command-detail">
            <h3>消息传播</h3>
            {result.events.items.map((s) => (
              <div key={s.shardId + ':' + s.key} className="action-note">
                <div>
                  <Tag color={s.state === 'PAUSED' ? 'warning' : undefined}>
                    {progressLabels[s.state]}
                  </Tag>
                  库 {s.shardId} · 版本 {s.aggregateVersion ?? '未知'} · 第 {s.round} 轮 · 尝试{' '}
                  {s.attempts} 次 {s.errorType}
                </div>
                <span className="mono">{s.key}</span>
                <span>
                  分区 {s.brokerPartition ?? '未知'} · 偏移 {s.brokerOffset ?? '未知'}
                </span>
              </div>
            ))}
            {!result.events.items.length && <span>本批没有传播记录</span>}
            <CursorButtons
              label="传播"
              stack={active.events}
              next={result.events.nextCursor}
              onChange={(events) => setSearch({ ...active, events })}
            />
          </section>
        </>
      )}
    </div>
  );
}

function CommandSummary({ result, root }: { result: CatalogCommand; root: boolean }) {
  const { targets: t, state } = result;
  return (
    <div className="catalog-mobile">
      <div className="catalog-links">
        <Tag
          color={
            state === 'PAUSED' || state === 'REJECTED'
              ? 'warning'
              : state === 'COMPLETED'
                ? 'success'
                : 'processing'
          }
        >
          {commandLabels[state]}
        </Tag>
        {result.phase !== state && `阶段 ${result.phase} · `}{' '}
        {result.hasResult ? '有结果' : '无结果'} {result.errorType}
      </div>
      {root && result.advertiserId && <strong>广告主 #{result.advertiserId}</strong>}
      <span>
        目标 {t.total ?? '未知'} · 完成 {t.completed ?? '未知'} · 待处理 {t.pending ?? '未知'}
      </span>
      <span>
        冲突 {t.conflicts ?? '未知'} · 暂停 {t.paused ?? '未知'} · 取消 {t.cancelled ?? '未知'}
      </span>
      <div className="action-note">
        命令完成后仍需核对传播状态。步骤与传播分别跨库读取，批次之间可能发生变化。
        {state === 'PAUSED' && '请联系目录负责人核验，勿重复提交。'}
      </div>
    </div>
  );
}
