import { Link } from 'react-router-dom';
import { features } from '../../config/features';
import ItemMetaNotice from '../../components/explain/ItemMetaNotice';
import { useMemo, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { Button, Card, Input, InputNumber, Space, Statistic, Tag, Typography } from 'antd';
import { getFeed } from '../../api/feed';
import { queryKeys } from '../../api/queryKeys';
import { DebugError, DebugSnapshot } from '../../components/debug/DebugSnapshot';
import { useDebugParams, executionOptions } from '../../hooks/useDebugParams';
import { useItemMeta } from '../../hooks/useItemMeta';
import { AppstoreOutlined } from '@ant-design/icons';
import RecallTags from '../../components/explain/RecallTags';
import FunnelBand from '../../components/funnel/FunnelBand';
import EmptyState from '../../components/EmptyState';
import PageHeader from '../../components/PageHeader';
import DebugField from '../../components/debug/DebugField';
import { deriveFeedStages } from '../../components/funnel/derive';
import { channelColor } from '../../components/explain/channelColors';
import { ACCENTS, BRAND, STATUS, hexOfPreset } from '../../theme/tokens';
import TracePanel from '../../components/explain/TracePanel';

import SandboxFeedConsole from './SandboxFeedConsole';

type FeedParams = { userId: number; size: number; scene: string; q: string };

export default function FeedConsole() {
  return import.meta.env.VITE_FEED_EXPOSURE_SANDBOX_ENABLED === 'true' ? (
    <SandboxFeedConsole />
  ) : (
    <LegacyFeedConsole />
  );
}

function LegacyFeedConsole() {
  const { applied, setApplied, key, userId, scene } = useDebugParams<FeedParams>({
    userId: 1,
    size: 12,
    scene: 'feed',
    q: '',
  });
  const [size, setSize] = useState(applied.size);
  const [q, setQ] = useState(applied.q);

  const dirty =
    userId !== applied.userId ||
    q !== applied.q ||
    scene !== applied.scene ||
    size !== applied.size;
  const [started, setStarted] = useState(false);
  const query = useQuery({
    enabled: started,
    ...executionOptions,
    queryKey: key(queryKeys.feed(applied)),
    queryFn: () => getFeed(applied),
  });

  const entries = useMemo(() => query.data?.entries ?? [], [query.data]);
  const mix = query.data?.mix;
  const adCount = entries.filter((e) => e.ad).length;
  // 只给自然结果查元数据(广告标题走广告侧,feed entry 未携带);裸 #itemId 显示成真实标题。
  const meta = useItemMeta(
    entries.filter((e) => !e.ad && Number.isSafeInteger(e.itemId)).map((e) => e.itemId),
  );
  const stages = useMemo(() => deriveFeedStages(entries), [entries]);
  const flowing = !!query.data && !query.isFetching;

  const run = () => {
    setStarted(true);
    setApplied({ userId, size, scene, q });
  };

  return (
    <Space direction="vertical" size={16} style={{ width: '100%' }}>
      <PageHeader
        title="混排 Feed"
        accent={ACCENTS.rerank}
        description="自然结果与广告按位次混排。"
      />
      <Card size="small" variant="borderless">
        <Space wrap>
          <DebugField label="条数">
            <InputNumber
              precision={0}
              min={1}
              max={100}
              value={size}
              onChange={(v) => v && setSize(v)}
            />
          </DebugField>
          <DebugField label="查询词">
            <Input
              allowClear
              placeholder="可选"
              value={q}
              onChange={(e) => setQ(e.target.value)}
              style={{ width: 200 }}
              onPressEnter={(e) => {
                if (!e.nativeEvent.isComposing) run();
              }}
            />
          </DebugField>
          <Button type="primary" loading={query.isFetching} onClick={run}>
            拉取混排 Feed
          </Button>
        </Space>
      </Card>
      <DebugSnapshot applied={applied} dirty={dirty} />
      {features.operations && query.data && (
        <p>
          广告频控 ·{' '}
          {mix?.state === 'ok'
            ? mix.beforeCap + ' → ' + mix.afterCap
            : mix?.state === 'disabled'
              ? '未启用或缺查询词'
              : mix?.state === 'unavailable'
                ? '广告服务降级，保留自然结果'
                : '缺少阶段证据'}{' '}
          · 实际插入位{' '}
          {entries
            .filter((x) => x.ad)
            .map((x) => x.position)
            .join('、') || '无'}
        </p>
      )}
      <ItemMetaNotice meta={meta} />

      {query.isSuccess && (
        <Space size={24} wrap>
          <Statistic title="总条数" value={entries.length} />
          <Statistic title="广告条数" value={adCount} valueStyle={{ color: '#d48806' }} />
          <Statistic
            title="Ad Load"
            value={entries.length ? (adCount / entries.length) * 100 : '无样本'}
            precision={1}
            suffix={entries.length ? '%' : ''}
          />
        </Space>
      )}

      <Card
        title={query.isSuccess ? `Feed (${entries.length})` : 'Feed'}
        extra={
          query.data ? (
            <TracePanel
              traceId={query.data.traceId}
              requestId={query.data.requestId}
              raw={query.data}
            />
          ) : null
        }
      >
        {query.isPending && !query.isFetching ? (
          <Typography.Text>手动拉取会更新频控</Typography.Text>
        ) : query.isError ? (
          <DebugError error={query.error} />
        ) : query.isFetching && !query.data ? (
          <Typography.Text type="secondary">加载中…</Typography.Text>
        ) : entries.length === 0 ? (
          <EmptyState
            icon={<AppstoreOutlined />}
            accent={ACCENTS.rerank}
            title="暂无混排 Feed"
            description="检查自然推荐与广告是否就绪。"
            action={
              <Button type="primary" onClick={run}>
                拉取混排 Feed
              </Button>
            }
          />
        ) : (
          <Space direction="vertical" size={8} style={{ width: '100%' }}>
            {entries.map((e) => (
              <div
                key={`${e.position}-${e.ad ? 'ad' : 'nat'}-${e.ad ? e.adIdText : e.itemIdText}`}
                className="itc-row"
                style={{
                  background: e.ad ? '#fffbe6' : '#fff',
                  borderLeft: `3px solid ${
                    e.ad
                      ? hexOfPreset('gold')
                      : e.recallFrom.length
                        ? hexOfPreset(channelColor(e.recallFrom[0]))
                        : BRAND
                  }`,
                }}
              >
                <div className="itc-rank" style={{ color: '#8a94a6', background: '#f2f4f8' }}>
                  {e.position}
                </div>
                <div style={{ flex: 1, minWidth: 0 }}>
                  <Space size={8} wrap>
                    {e.ad ? (
                      <>
                        <Tag color="gold">赞助</Tag>
                        {mix?.titles[e.adIdText ?? '']}
                        {features.operations &&
                          features.catalogPages &&
                          /^[1-9]\d*$/.test(e.adIdText ?? '') && (
                            <Link to={'/advertiser/ad/' + e.adIdText}>广告详情</Link>
                          )}
                      </>
                    ) : null}
                    {!e.ad && meta.lookup(e.itemId)?.title ? (
                      <>
                        <Typography.Text strong className="item-title">
                          {meta.lookup(e.itemId)!.title}
                        </Typography.Text>
                        <Typography.Text type="secondary" className="mono" style={{ fontSize: 12 }}>
                          #{e.itemIdText}
                        </Typography.Text>
                      </>
                    ) : (
                      <Typography.Text strong className="mono">
                        {e.ad ? `ad #${e.adIdText}` : `#${e.itemIdText}`}
                      </Typography.Text>
                    )}
                    <RecallTags channels={e.recallFrom} />
                  </Space>
                  {e.reason ? (
                    <div style={{ color: '#666', fontSize: 13, marginTop: 2 }}>{e.reason}</div>
                  ) : null}
                </div>
                <span className="mono" style={{ fontSize: 12, color: '#666' }}>
                  score {e.score.toFixed(4)}
                </span>
              </div>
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
    </Space>
  );
}
