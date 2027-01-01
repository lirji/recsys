import { AccountDrill } from '../adv/DailyReport';
import { features } from '../../config/features';
import ErrorBoundary from '../../components/ErrorBoundary';
import { formatError } from '../../api/errors';
import SandboxSearchAdsConsole from './SandboxSearchAdsConsole';
import SandboxActionAdsConsole from './SandboxActionAdsConsole';
import { SANDBOX_CLICK_ENABLED, SANDBOX_CONVERSION_ENABLED } from '../../config/sandboxActions';
import { Suspense, lazy, useEffect, useMemo, useRef, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import {
  Alert,
  Button,
  Card,
  Grid,
  Input,
  InputNumber,
  Modal,
  Space,
  Segmented,
  Table,
  Tag,
  Tooltip,
  Typography,
} from 'antd';
import type { ColumnsType } from 'antd/es/table';

import { getSearchAds } from '../../api/ads';
import { queryKeys } from '../../api/queryKeys';
import { DebugError, DebugSnapshot } from '../../components/debug/DebugSnapshot';
import { useRequestHistory, type HistoryEntry } from '../../hooks/useRequestHistory';
import { useDebugParams, executionOptions } from '../../hooks/useDebugParams';
import type { SponsoredAd, SearchAdsResponse } from '../../api/types';
import { channelColor } from '../../components/explain/channelColors';
import {
  DollarOutlined,
  HistoryOutlined,
  ShareAltOutlined,
  ThunderboltOutlined,
} from '@ant-design/icons';
import FunnelBand from '../../components/funnel/FunnelBand';
import { ChartSkeleton } from '../../components/Skeletons';
import EmptyState from '../../components/EmptyState';
import PageHeader from '../../components/PageHeader';
import HistoryDrawer from '../../components/debug/HistoryDrawer';
import DebugField from '../../components/debug/DebugField';
import ResultDiff from '../../components/debug/ResultDiff';
import BiddingReplay from '../../components/debug/BiddingReplay';
import CollapsibleCard from '../../components/CollapsibleCard';
import { deriveAdStages } from '../../components/funnel/derive';
import { ACCENTS, BRAND, STATUS } from '../../theme/tokens';
import TracePanel from '../../components/explain/TracePanel';
import { formatId } from '../../utils/formatId';
import { adPriceUnit } from '../../utils/adPricing';

type AdParams = {
  userId: number;
  scene: string;
  q: string;
  slots: number;
};

const adLabel = (p: AdParams) => `u${p.userId} · slots ${p.slots} · ${p.scene} · q="${p.q}"`;

// 竞价链路图含 echarts —— 本页是急加载路由,故懒加载,保 echarts 不进首屏包。
const AdBiddingChart = lazy(() => import('../../components/charts/AdBiddingChart'));

const fmt = (n: number, d = 4) => (Number.isFinite(n) ? n.toFixed(d) : '—');

function LegacySearchAdsConsole() {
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
  } = useDebugParams<AdParams>({ userId: 1, scene: 'feed', q: 'action', slots: 3 });
  const [q, setQ] = useState(initial.q);
  const [slots, setSlots] = useState(initial.slots);
  const dirty =
    userId !== applied.userId ||
    q !== applied.q ||
    scene !== applied.scene ||
    slots !== applied.slots;
  const [started, start] = useState(false);
  const query = useQuery({
    ...executionOptions,
    queryKey: key(queryKeys.searchAds(applied)),
    queryFn: () => getSearchAds(applied),
    enabled: started && !!applied.q.trim(),
  });

  const history = useRequestHistory<AdParams, SearchAdsResponse>(20, 'SearchAds:' + applied.userId);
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

  const ads = useMemo(() => query.data?.ads ?? [], [query.data]);
  const stages = useMemo(() => deriveAdStages(ads), [ads]);
  const flowing = !!query.data && !query.isFetching;
  const selectedEntries = history.entries.filter((e) => history.selected.includes(e.id));

  const run = () => {
    if (!q.trim()) {
      message.warning(formatError('SEARCH_QUERY_REQUIRED'));
      return;
    }
    start(true);
    setApplied({ userId, scene, q, slots });
  };

  const rerun = (e: HistoryEntry<AdParams, SearchAdsResponse>) => {
    const p = e.params;
    setQ(p.q);
    setSlots(p.slots);
    if (p.userId !== userId) setUserId(p.userId);
    if (p.scene !== scene) setScene(p.scene);
    start(true);
    setApplied(p);
    setDrawerOpen(false);
  };

  const adInfo = (r: SponsoredAd) => {
    const ids = [
      formatId(r.adId) && `ad ${formatId(r.adId)}`,
      formatId(r.advertiserId) && `广告主 ${formatId(r.advertiserId)}`,
      formatId(r.creativeId) && `创意 ${formatId(r.creativeId)}`,
    ].filter(Boolean);
    return (
      <div>
        <Space size={6} wrap>
          <Typography.Text strong>{r.title || `#${r.itemId}`}</Typography.Text>
          {r.bidType ? <Tag>{r.bidType}</Tag> : null}
        </Space>
        {ids.length ? (
          <div>
            <Typography.Text type="secondary" className="mono action-note">
              {ids.join(' · ')}
            </Typography.Text>
          </div>
        ) : null}
      </div>
    );
  };
  const compact = Grid.useBreakpoint().md === false;
  const columns: ColumnsType<SponsoredAd> = compact
    ? [
        {
          title: '广告与排序分',
          key: 'money',
          sorter: (a, b) => b.ecpm - a.ecpm,
          render: (_, r) => (
            <div className="catalog-mobile">
              <Space wrap>
                <b>第 {r.position} 位</b>
                <Tag color={channelColor(r.channel)}>{r.channel}</Tag>
              </Space>
              {adInfo(r)}
              <span className="mono">排序分 {fmt(r.ecpm)}</span>
              <strong>
                计价单价 {fmt(r.chargedPrice)} {adPriceUnit(r.bidType)}
              </strong>
            </div>
          ),
        },
      ]
    : [
        { title: '位次', dataIndex: 'position', width: 56, render: (p: number) => <b>{p}</b> },
        {
          title: '广告',
          key: 'ad',
          render: (_, r) => adInfo(r),
        },
        {
          title: '通道',
          dataIndex: 'channel',
          width: 110,
          render: (c: string) => <Tag color={channelColor(c)}>{c}</Tag>,
        },
        {
          title: (
            <Tooltip title="eCPM 是排序分；计价单价是竞价报价，实际消费需查询账本">
              排序分 / 计价单价
            </Tooltip>
          ),
          key: 'money',
          width: 130,
          render: (_, r) => (
            <div>
              <span className="mono">{fmt(r.ecpm)}</span>
              <div>
                <Typography.Text strong style={{ color: BRAND }} className="mono">
                  {fmt(r.chargedPrice)}
                </Typography.Text>
                <Typography.Text type="secondary" style={{ fontSize: 11 }}>
                  {' '}
                  {adPriceUnit(r.bidType)}
                </Typography.Text>
              </div>
            </div>
          ),
          sorter: (a, b) => b.ecpm - a.ecpm,
        },
      ];

  return (
    <Space direction="vertical" size={16} style={{ width: '100%' }}>
      <PageHeader
        title="搜索广告"
        accent={ACCENTS.ad}
        description="召回 → 门槛 → 出价 → GSP。"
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
              style={{ width: 240 }}
              onPressEnter={(e) => {
                if (!e.nativeEvent.isComposing) run();
              }}
            />
          </DebugField>
          <DebugField label="广告位数">
            <InputNumber
              precision={0}
              min={1}
              max={10}
              value={slots}
              onChange={(v) => v && setSlots(v)}
            />
          </DebugField>
          <Button type="primary" loading={query.isFetching} onClick={run}>
            检索广告
          </Button>
        </Space>
      </Card>
      <DebugSnapshot applied={applied} dirty={dirty} />
      {query.data && query.data.userId !== applied.userId && (
        <Typography.Text type="warning">返回用户与请求不符，禁止回传。</Typography.Text>
      )}

      <Card
        title={`赞助广告 (${ads.length})`}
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
          <Typography.Text>手动检索候选。当前结果不具备回传资格。</Typography.Text>
        ) : query.isError ? (
          <DebugError error={query.error} />
        ) : (
          <Table<SponsoredAd>
            size="small"
            rowKey={(r) => r.position}
            columns={columns}
            dataSource={ads}
            loading={query.isFetching}
            pagination={false}
            scroll={compact ? undefined : { x: 720 }}
            locale={{
              emptyText: (
                <EmptyState
                  icon={<DollarOutlined />}
                  accent={ACCENTS.ad}
                  title="暂无广告"
                  description="检查是否已 seed-ads、query 是否命中竞价词。"
                />
              ),
            }}
          />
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

      {ads.length > 0 ? (
        <>
          <CollapsibleCard
            deferMount
            title="竞价报价 · 按各广告计费单位"
            icon={<ThunderboltOutlined />}
            accent={ACCENTS.ad}
            defaultOpen={false}
          >
            <ErrorBoundary
              fallback={
                <Alert
                  type="warning"
                  showIcon
                  message="报价图未能加载，仍可在上方广告列表查阅报价。"
                />
              }
            >
              <Suspense fallback={<ChartSkeleton height={340} />}>
                <AdBiddingChart ads={ads} />
              </Suspense>
            </ErrorBoundary>
          </CollapsibleCard>
          <CollapsibleCard
            title="竞价链路逐步重放"
            icon={<ThunderboltOutlined />}
            accent={ACCENTS.ad}
            defaultOpen={false}
          >
            <BiddingReplay ads={ads} />
          </CollapsibleCard>
        </>
      ) : null}

      <HistoryDrawer<AdParams, SearchAdsResponse>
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
            {adLabel(e.params)} → {e.data.ads.length} 条
          </span>
        )}
      />

      <Modal
        title="A/B 竞价对比"
        open={compareOpen}
        onCancel={() => setCompareOpen(false)}
        footer={null}
        width={920}
      >
        {selectedEntries.some((e) => e.data.ads.some((a) => !a.adId)) ? (
          <span>缺少精确广告标识，无法可靠对比。</span>
        ) : selectedEntries.length === 2 ? (
          <ResultDiff<SponsoredAd>
            aLabel={adLabel(selectedEntries[1].params)}
            bLabel={adLabel(selectedEntries[0].params)}
            aItems={selectedEntries[1].data.ads}
            bItems={selectedEntries[0].data.ads}
            keyOf={(t) => t.adId}
            primary={(t) => (
              <span>
                <Typography.Text strong>{t.title || `#${t.itemId}`}</Typography.Text>{' '}
                <span className="mono" style={{ fontSize: 12, color: '#8a94a6' }}>
                  ad{t.adId}
                </span>
              </span>
            )}
            columns={[
              { label: 'eCPM', get: (t) => t.ecpm, fmt: (n) => n.toFixed(4) },
              { label: '计价单价（各自单位）', get: (t) => t.chargedPrice, fmt: (n) => fmt(n) },
            ]}
          />
        ) : (
          <Typography.Text type="secondary">请在历史抽屉里勾选两条记录。</Typography.Text>
        )}
      </Modal>
    </Space>
  );
}

const SettlementLookup = lazy(() => import('./SettlementLookup'));
export default function SearchAdsConsole() {
  const [mode, setMode] = useState('existing');
  if (features.dailyReports)
    return (
      <div className="ad-work">
        <Card size="small" title="候选与投放凭证">
          <p>
            候选及报价不证明已投放。点击需核验曝光凭证，转化需有效归因依据，独立转化按订单原号查询。仅凭广告编号不能回传。
          </p>
          <p>在账户报表核对已入账与未决金额，或按授权进入隔离模拟。模拟不会产生投放凭证。</p>
          <AccountDrill />
          <Suspense fallback={null}>
            <SettlementLookup />
          </Suspense>
        </Card>
        <LegacySearchAdsConsole />
      </div>
    );
  const existing =
    import.meta.env.VITE_SANDBOX_EXPOSURE_ENABLED === 'true' ? (
      <SandboxSearchAdsConsole />
    ) : (
      <LegacySearchAdsConsole />
    );
  if (!SANDBOX_CLICK_ENABLED && !SANDBOX_CONVERSION_ENABLED) return existing;
  return (
    <Space direction="vertical" size={16} style={{ width: '100%' }}>
      <div style={{ maxWidth: '100%', overflowX: 'auto' }}>
        <Segmented
          value={mode}
          onChange={setMode}
          options={[
            {
              value: 'existing',
              label:
                import.meta.env.VITE_SANDBOX_EXPOSURE_ENABLED === 'true'
                  ? 'CPM Sandbox'
                  : '原搜索广告',
            },
            ...(SANDBOX_CLICK_ENABLED ? [{ value: 'click', label: 'CPC / OCPC Sandbox' }] : []),
            ...(SANDBOX_CONVERSION_ENABLED ? [{ value: 'conversion', label: 'CPA Sandbox' }] : []),
          ]}
        />
      </div>
      {mode === 'click' || mode === 'conversion' ? (
        <SandboxActionAdsConsole key={mode} mode={mode} />
      ) : (
        existing
      )}
    </Space>
  );
}
