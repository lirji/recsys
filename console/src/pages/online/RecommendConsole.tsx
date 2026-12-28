import ItemMetaNotice from '../../components/explain/ItemMetaNotice';
import { showApiError } from '../../api/errors';
import SandboxNaturalConsole from './SandboxNaturalConsole';
import { NaturalKind } from '../../api/naturalExposure';
import { useEffect, useMemo, useRef, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { Button, Card, Input, InputNumber, Modal, Space, Typography } from 'antd';
import { getRecommend } from '../../api/recommend';
import { queryKeys } from '../../api/queryKeys';
import { makeEvent, reportBehavior } from '../../api/behavior';
import { DebugError, DebugSnapshot } from '../../components/debug/DebugSnapshot';
import { useRequestHistory, type HistoryEntry } from '../../hooks/useRequestHistory';
import { useDebugParams, executionOptions } from '../../hooks/useDebugParams';
import { useItemMeta } from '../../hooks/useItemMeta';
import { HistoryOutlined, ShareAltOutlined, ThunderboltOutlined } from '@ant-design/icons';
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

type RecParams = {
  userId: number;
  size: number;
  scene: string;
  q: string;
};

const label = (p: RecParams) =>
  `u${p.userId} · size ${p.size} · ${p.scene}${p.q ? ` · q="${p.q}"` : ''}`;

function LegacyRecommendConsole() {
  const {
    initial,
    applied,
    setApplied,
    key,
    userId,
    scene,
    setUserId,
    message,
    shareLink,
    setScene,
  } = useDebugParams<RecParams>({ userId: 1, size: 10, scene: 'feed', q: '' });
  const [size, setSize] = useState(initial.size);
  const [q, setQ] = useState(initial.q);
  const dirty =
    userId !== applied.userId ||
    q !== applied.q ||
    scene !== applied.scene ||
    size !== applied.size;
  const query = useQuery({
    ...executionOptions,
    queryKey: key(queryKeys.recommend(applied)),
    // 调试台默认带 explain=true:拿真实逐阶段计数 + 打分分解(explain 请求后端旁路缓存)。
    queryFn: () => getRecommend({ ...applied, explain: true }),
  });

  const history = useRequestHistory<RecParams, RecommendResponse>();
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

  const run = () => setApplied({ userId, size, scene, q });

  const rerun = (e: HistoryEntry<RecParams, RecommendResponse>) => {
    const p = e.params;
    setSize(p.size);
    setQ(p.q);
    if (p.userId !== userId) setUserId(p.userId);
    if (p.scene !== scene) setScene(p.scene);
    setApplied(p);
    setDrawerOpen(false);
  };

  const items = useMemo(() => query.data?.items ?? [], [query.data]);
  const maxScore = items.reduce((m, it) => Math.max(m, it.score), 0);
  const meta = useItemMeta(items.map((it) => it.itemId));
  const explain = query.data?.explain ?? null;
  const stages = useMemo(() => deriveRecStages(items, explain), [items, explain]);
  const flowing = !!query.data && !query.isFetching;

  // 选中做对比的两条(entries 已按时间倒序 → [0]=较新=B,[1]=较旧=A)。
  const selectedEntries = history.entries.filter((e) => history.selected.includes(e.id));

  const report = async (item: RecommendItem, action: 'IMPRESSION' | 'CLICK') => {
    try {
      const deliveredUserId = query.data?.userId ?? applied.userId;
      const deliveredScene = query.data?.scene ?? applied.scene;
      await reportBehavior(
        makeEvent(deliveredUserId, item.itemId, action, deliveredScene, 1.0, item.exposureId),
      );
      message.success(`已上报 ${action} · item ${item.itemId}`);
    } catch (e) {
      showApiError(e, (text) => message.error('上报失败: ' + text));
    }
  };

  return (
    <Space direction="vertical" size={16} style={{ width: '100%' }}>
      <PageHeader
        title="推荐"
        accent={ACCENTS.recall}
        description="召回 → 排序 → 重排。带查询词则走 query 驱动。"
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
      <Card size="small" bordered={false}>
        <Space wrap>
          <DebugField label="条数">
            <InputNumber
              precision={0}
              min={1}
              max={200}
              value={size}
              onChange={(v) => v && setSize(v)}
            />
          </DebugField>
          <DebugField label="查询词">
            <Input
              allowClear
              placeholder="可选,带词则走搜索式推荐"
              value={q}
              onChange={(e) => setQ(e.target.value)}
              style={{ width: 240 }}
              onPressEnter={(e) => {
                if (!e.nativeEvent.isComposing) run();
              }}
            />
          </DebugField>
          <Button type="primary" loading={query.isFetching} onClick={run}>
            获取推荐
          </Button>
        </Space>
      </Card>
      <DebugSnapshot applied={applied} dirty={dirty} />
      <ItemMetaNotice meta={meta} />

      <Card
        title={`推荐结果 (${items.length})`}
        extra={query.data ? <TracePanel traceId={query.data.traceId} raw={query.data} /> : null}
      >
        {query.isError ? (
          <DebugError error={query.error} />
        ) : query.isFetching && !query.data ? (
          <ResultRowsSkeleton rows={size > 8 ? 8 : size} />
        ) : items.length === 0 ? (
          <EmptyState
            icon={<ThunderboltOutlined />}
            accent={ACCENTS.recall}
            title="暂无推荐结果"
            description="检查是否已灌数据 / 向量,或 rec-engine 是否启动。"
            action={
              <Button type="primary" onClick={run}>
                获取推荐
              </Button>
            }
          />
        ) : (
          <Space direction="vertical" size={8} style={{ width: '100%' }}>
            {items.map((it, i) => (
              <ItemCard
                key={it.itemId}
                item={it}
                rank={i + 1}
                maxScore={maxScore}
                meta={meta.lookup(it.itemId)}
                breakdown={explain?.scores?.[it.itemId]}
                actions={
                  <>
                    <Button size="small" disabled={dirty} onClick={() => report(it, 'IMPRESSION')}>
                      曝光
                    </Button>
                    <Button
                      size="small"
                      type="primary"
                      ghost
                      disabled={dirty}
                      onClick={() => report(it, 'CLICK')}
                    >
                      👍 点击
                    </Button>
                  </>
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

      <HistoryDrawer<RecParams, RecommendResponse>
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
            aLabel={label(selectedEntries[1].params)}
            bLabel={label(selectedEntries[0].params)}
            aItems={selectedEntries[1].data.items}
            bItems={selectedEntries[0].data.items}
            keyOf={(t) => t.itemId}
            primary={(t) => <span className="mono">#{t.itemId}</span>}
            columns={[{ label: '分数', get: (t) => t.score, fmt: (n) => n.toFixed(4) }]}
          />
        ) : (
          <Typography.Text type="secondary">请在历史抽屉里勾选两条记录。</Typography.Text>
        )}
      </Modal>
    </Space>
  );
}

export default function RecommendConsole() {
  return import.meta.env.VITE_NATURAL_EXPOSURE_SANDBOX_ENABLED === 'true' ? (
    <SandboxNaturalConsole mode={NaturalKind.RECOMMEND} />
  ) : (
    <LegacyRecommendConsole />
  );
}
