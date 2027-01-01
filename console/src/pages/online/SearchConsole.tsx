import { Link, useLocation } from 'react-router-dom';
import { features } from '../../config/features';
import Execution from '../../components/debug/Execution';
import ItemMetaNotice from '../../components/explain/ItemMetaNotice';
import { formatError } from '../../api/errors';
import SandboxNaturalConsole from './SandboxNaturalConsole';
import { NaturalKind } from '../../api/naturalExposure';
import { useEffect, useMemo, useRef, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { Button, Card, Input, InputNumber, Modal, Space, Typography } from 'antd';
import { getSearch } from '../../api/recommend';
import { queryKeys } from '../../api/queryKeys';
import NaturalActions from '../../components/debug/NaturalActions';
import { DebugError, DebugSnapshot } from '../../components/debug/DebugSnapshot';
import { useRequestHistory, type HistoryEntry } from '../../hooks/useRequestHistory';
import { useDebugParams, executionOptions } from '../../hooks/useDebugParams';
import { useItemMeta } from '../../hooks/useItemMeta';
import { HistoryOutlined, SearchOutlined, ShareAltOutlined } from '@ant-design/icons';
import ItemCard from '../../components/explain/ItemCard';
import { ResultRowsSkeleton } from '../../components/Skeletons';
import EmptyState from '../../components/EmptyState';
import PageHeader from '../../components/PageHeader';
import HistoryDrawer from '../../components/debug/HistoryDrawer';
import DebugField from '../../components/debug/DebugField';
import ResultDiff from '../../components/debug/ResultDiff';
import FunnelBand from '../../components/funnel/FunnelBand';
import { deriveRecStages } from '../../components/funnel/derive';
import { ACCENTS, STATUS } from '../../theme/tokens';
import TracePanel from '../../components/explain/TracePanel';
import type { RecommendItem, RecommendResponse } from '../../api/types';

type SearchParams = {
  userId: number;
  size: number;
  q: string;
};

const label = (p: SearchParams) => `u${p.userId} · size ${p.size} · q="${p.q}"`;

function LegacySearchConsole() {
  const draft = useLocation().state?.searchDraft;
  const fromQuery = typeof draft === 'string' && features.operations;
  const { initial, applied, setApplied, key, batch, userId, setUserId, message, shareLink } =
    useDebugParams<SearchParams>({ userId: 1, size: 10, q: fromQuery ? '' : 'action' });
  const [size, setSize] = useState(initial.size);
  const [q, setQ] = useState<string>(fromQuery ? draft : initial.q);
  const dirty = userId !== applied.userId || q !== applied.q || size !== applied.size;
  const query = useQuery({
    ...executionOptions,
    queryKey: key(queryKeys.search(applied)),
    // 调试台默认带 explain=true:真实逐阶段计数 + 打分分解(explain 请求后端旁路缓存)。
    queryFn: () => getSearch({ ...applied, explain: true }),
    enabled: !!applied.q.trim(),
  });

  const history = useRequestHistory<SearchParams, RecommendResponse>(
    20,
    'Search:' + applied.userId,
  );
  const fetchStart = useRef(0);
  const [drawerOpen, setDrawerOpen] = useState(false);
  const [compareOpen, setCompareOpen] = useState(false);

  useEffect(() => {
    if (query.isFetching) fetchStart.current = performance.now();
  }, [query.isFetching]);
  useEffect(() => {
    if (query.isFetchedAfterMount && query.isSuccess && query.data && fetchStart.current > 0) {
      history.push(
        applied,
        query.data,
        Math.max(0, Math.round(performance.now() - fetchStart.current)),
      );
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [query.dataUpdatedAt]);

  const items = useMemo(() => query.data?.items ?? [], [query.data]);
  const maxScore = items.reduce((m, it) => Math.max(m, it.score), 0);
  const meta = useItemMeta(items.map((it) => it.itemId));
  const explain = query.data?.explain ?? null;
  const stages = useMemo(() => deriveRecStages(items, explain), [items, explain]);
  const flowing = !!query.data && !query.isFetching;
  const selectedEntries = history.entries.filter((e) => history.selected.includes(e.id));

  const run = () => {
    if (!q.trim()) {
      message.warning(formatError('SEARCH_QUERY_REQUIRED'));
      return;
    }
    setApplied({ userId, size, q });
  };

  const rerun = (e: HistoryEntry<SearchParams, RecommendResponse>) => {
    const p = e.params;
    setSize(p.size);
    setQ(p.q);
    if (p.userId !== userId) setUserId(p.userId);
    setApplied(p);
    setDrawerOpen(false);
  };

  return (
    <Space direction="vertical" size={16} style={{ width: '100%' }}>
      <PageHeader
        title="搜索"
        accent={ACCENTS.rank}
        description="词法 + 向量混合检索,相关性主导。"
        extra={
          <Space>
            <Button icon={<ShareAltOutlined />} onClick={shareLink}>
              分享
            </Button>
            <Button icon={<HistoryOutlined />} onClick={() => setDrawerOpen(true)}>
              历史 ({history.entries.length})
            </Button>
          </Space>
        }
      />
      <Card size="small" variant="borderless">
        <Space wrap>
          <DebugField label="查询词">
            <Input
              value={q}
              onChange={(e) => setQ(e.target.value)}
              style={{ width: 260 }}
              placeholder="搜索词"
              onPressEnter={(e) => {
                if (!e.nativeEvent.isComposing) run();
              }}
            />
          </DebugField>
          <DebugField label="条数">
            <InputNumber
              precision={0}
              min={1}
              max={200}
              value={size}
              onChange={(v) => v && setSize(v)}
            />
          </DebugField>
          <Button type="primary" loading={query.isFetching} onClick={run}>
            搜索
          </Button>
        </Space>
      </Card>
      {features.operations && (
        <Link to="/query" state={{ parseDraft: q }}>
          在 Query 理解中查看
        </Link>
      )}
      <DebugSnapshot applied={applied} dirty={dirty} />
      <Execution data={query.data} />
      <ItemMetaNotice meta={meta} />

      <Card
        title={`搜索结果 (${items.length})`}
        extra={query.data ? <TracePanel traceId={query.data.traceId} raw={query.data} /> : null}
      >
        {query.isError ? (
          <DebugError error={query.error} />
        ) : query.isFetching && !query.data ? (
          <ResultRowsSkeleton rows={size > 8 ? 8 : size} />
        ) : items.length === 0 ? (
          <EmptyState
            icon={<SearchOutlined />}
            accent={ACCENTS.rank}
            title="暂无搜索结果"
            description="本次未返回物料。缺少召回或过滤证据时，原因未知。"
            action={
              <Button type="primary" onClick={run}>
                搜索
              </Button>
            }
          />
        ) : (
          <Space direction="vertical" size={8} style={{ width: '100%' }}>
            {items.map((it, i) => (
              <ItemCard
                highlight={applied.q.trim()}
                key={JSON.stringify([batch, it.itemId, it.exposureId, i])}
                item={it}
                rank={i + 1}
                maxScore={maxScore}
                meta={meta.lookup(it.itemId)}
                breakdown={explain?.scores?.[it.itemId]}
                actions={
                  <Space wrap>
                    {features.operations &&
                      features.business &&
                      Number.isSafeInteger(it.itemId) && (
                        <Link to={'/items/' + it.itemId}>物料详情</Link>
                      )}
                    <NaturalActions
                      item={it}
                      batch={batch}
                      userId={applied.userId}
                      scene="search"
                      disabled={dirty || query.isFetching}
                      allowImpression={false}
                    />
                  </Space>
                }
              />
            ))}
          </Space>
        )}
      </Card>

      <FunnelBand
        dense
        collapsible
        defaultOpen={false}
        stages={stages}
        flowing={flowing}
        status={flowing ? { color: STATUS.online, label: '在线', pulse: true } : undefined}
      />

      <HistoryDrawer<SearchParams, RecommendResponse>
        open={drawerOpen}
        onClose={() => setDrawerOpen(false)}
        entries={history.entries}
        selected={history.selected}
        onToggleSelect={history.toggleSelect}
        onRerun={rerun}
        rerunDisabled={query.isFetching}
        onClear={history.clear}
        onCompare={() => {
          setCompareOpen(true);
          setDrawerOpen(false);
        }}
        renderSummary={(e) => (
          <span className="mono" style={{ fontSize: 12 }}>
            {label(e.params)} → {e.data.items.length} 条
          </span>
        )}
      />

      <Modal
        title="A/B 结果对比"
        open={compareOpen}
        onCancel={() => setCompareOpen(false)}
        footer={null}
        width={880}
      >
        {selectedEntries.length === 2 ? (
          <ResultDiff<RecommendItem>
            independent
            aLabel={label(selectedEntries[1].params)}
            bLabel={label(selectedEntries[0].params)}
            aItems={selectedEntries[1].data.items}
            bItems={selectedEntries[0].data.items}
            keyOf={(t) => t.itemId}
            primary={(t) => (
              <span className="mono">
                {Number.isSafeInteger(t.itemId) ? '#' + t.itemId : 'ID 不可核验'}
              </span>
            )}
            columns={[{ label: '分数', get: (t) => t.score, fmt: (n) => n.toFixed(4) }]}
          />
        ) : (
          <Typography.Text type="secondary">请在历史抽屉里勾选两条记录。</Typography.Text>
        )}
      </Modal>
    </Space>
  );
}

export default function SearchConsole() {
  return import.meta.env.VITE_NATURAL_EXPOSURE_SANDBOX_ENABLED === 'true' ? (
    <SandboxNaturalConsole mode={NaturalKind.SEARCH} />
  ) : (
    <LegacySearchConsole />
  );
}
