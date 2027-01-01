import { features } from '../../config/features';
import DailyReport from './DailyReport';
import Access from './pilot/Access';
import { useEffect, useMemo } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { Alert, Button, Card, Grid, Space, Table } from 'antd';
import { BarChartOutlined, LineChartOutlined } from '@ant-design/icons';
import { ChartSkeleton } from '../../components/Skeletons';
import { useCatalogOrigin } from '../../components/adv/useCatalogOrigin';
import CatalogParent from '../../components/adv/CatalogParent';
import { Link, useParams } from 'react-router-dom';
import { advertiserReport } from '../../api/advertiser';
import { toApiError } from '../../api/client';
import type { AdReportRow } from '../../api/types';
import EBar from '../../components/charts/EBar';
import CollapsibleCard from '../../components/CollapsibleCard';
import { ACCENTS } from '../../theme/tokens';
import PageHeader from '../../components/PageHeader';
import SandboxBillingReportPanel from '../../components/adv/SandboxBillingReportPanel';
import { useScopedIdentity } from '../../hooks/useScopedIdentity';
import { SANDBOX_RECONCILIATION_ENABLED } from '../../config/sandboxActions';
import type { ExposureIdentity } from '../../api/exposure';

function rate(row: AdReportRow, key: 'ctr' | 'cvr') {
  const n = key === 'ctr' ? row.impressions : row.clicks;
  return Number.isSafeInteger(n) && n > 0 && Number.isFinite(row[key])
    ? +(row[key] * 100).toFixed(2)
    : null;
}
function rateLabel(row: AdReportRow, key: 'ctr' | 'cvr') {
  const n = key === 'ctr' ? row.impressions : row.clicks;
  const v = rate(row, key);
  return n === 0 ? '无样本' : v === null ? '未知' : v.toFixed(2) + '%';
}

export default function AdvertiserReport() {
  const { id } = useParams();
  const advertiserId = id ?? '';
  const { identity, failed, retry } = useScopedIdentity('ADVERTISER');
  const { source } = useCatalogOrigin(false);
  return (
    <Space direction="vertical" size={16} style={{ width: '100%', minWidth: 0 }}>
      <PageHeader
        title="广告主投放报表"
        extra={<CatalogParent source={source} owner={advertiserId} />}
        description={
          <span style={{ overflowWrap: 'anywhere' }}>
            广告主 #{advertiserId} · 账户日资金与历史事件统计分别展示
          </span>
        }
        accent={ACCENTS.gsp}
      />
      {failed ? (
        <Alert
          showIcon
          type="warning"
          message="无法确认报表身份，未读取账户数据"
          action={<Button onClick={retry}>重试身份确认</Button>}
        />
      ) : (
        <>
          {identity && features.dailyReports && (
            <>
              <Access owner={advertiserId} />
              <Access owner={advertiserId} area="finance">
                {(scope) => <DailyReport scope={scope} />}
              </Access>
            </>
          )}
          {SANDBOX_RECONCILIATION_ENABLED && (
            <SandboxBillingReportPanel
              key={advertiserId}
              advertiserId={advertiserId}
              identity={identity}
            />
          )}
          <LegacyAdvertiserReport advertiserId={advertiserId} identity={identity} />
        </>
      )}
    </Space>
  );
}

/** 旧事件统计独立加载；身份变化不能让它继续展示上个主体的缓存。 */
function LegacyAdvertiserReport({
  advertiserId,
  identity,
}: {
  advertiserId: string;
  identity: ExposureIdentity | null;
}) {
  const client = useQueryClient();
  const queryKey = useMemo(
    () => ['advertiser-report', identity?.scope, identity?.epoch, advertiserId],
    [identity?.scope, identity?.epoch, advertiserId],
  );
  const query = useQuery({
    queryKey,
    queryFn: ({ signal }) => advertiserReport(advertiserId, identity!, signal),
    enabled: !!identity,
    retry: false,
    gcTime: 0,
    refetchOnWindowFocus: false,
  });
  useEffect(() => {
    if (query.isError && [401, 403].includes(toApiError(query.error).status ?? 0))
      client.removeQueries({ queryKey, exact: true });
  }, [query.isError, query.error, queryKey, client]);
  const { md } = Grid.useBreakpoint();
  const nav = useCatalogOrigin(query.isSuccess && !query.isFetching && md !== undefined);
  const rows: AdReportRow[] = query.data ?? [];

  const labels = rows.map((r) => r.title || `#${r.adId}`);

  const compactColumns = [
    {
      title: '广告与历史事件',
      key: 'summary',
      render: (_: unknown, r: AdReportRow) => (
        <div className="catalog-mobile">
          <Link {...nav.origin(r.adId)} to={`/advertiser/ad/${r.adId}`}>
            <strong>
              {r.title || '广告详情'} · {r.adId}
            </strong>
          </Link>
          <span>
            曝光 {r.impressions} · 点击 {r.clicks} · 转化 {r.conversions}
          </span>
          <span>
            花费 {r.spend?.toFixed(2)} · eCPM{' '}
            {r.impressions === 0 ? '无样本' : (r.ecpm?.toFixed(2) ?? '未知')}
          </span>
          <span>
            CTR {rateLabel(r, 'ctr')} · CVR {rateLabel(r, 'cvr')}
          </span>
        </div>
      ),
    },
  ];
  const columns = [
    {
      title: 'adId',
      dataIndex: 'adId',
      width: 160,
      render: (id: string) => (
        <Link {...nav.origin(id)} to={`/advertiser/ad/${id}`}>
          {id}
        </Link>
      ),
    },
    { title: '标题', dataIndex: 'title', ellipsis: true },
    { title: '曝光', dataIndex: 'impressions', width: 90 },
    { title: '点击', dataIndex: 'clicks', width: 80 },
    { title: '转化', dataIndex: 'conversions', width: 80 },
    { title: '花费', dataIndex: 'spend', width: 100, render: (v: number) => v?.toFixed(2) },
    {
      title: 'CTR',
      dataIndex: 'ctr',
      width: 90,
      render: (_: number, r: AdReportRow) => rateLabel(r, 'ctr'),
    },
    {
      title: 'CVR',
      dataIndex: 'cvr',
      width: 90,
      render: (_: number, r: AdReportRow) => rateLabel(r, 'cvr'),
    },
    {
      title: 'eCPM',
      dataIndex: 'ecpm',
      width: 100,
      render: (v: number, r: AdReportRow) =>
        r.impressions === 0 ? '无样本' : (v?.toFixed(2) ?? '未知'),
    },
  ];

  if (!identity || query.isPending || query.isFetching)
    return (
      <Space direction="vertical" size={16} style={{ width: '100%' }}>
        <ChartSkeleton height={220} />
        <ChartSkeleton height={300} />
      </Space>
    );
  if (query.isError)
    return (
      <Alert
        type="error"
        showIcon
        message={toApiError(query.error).message}
        action={<Button onClick={() => void query.refetch()}>重试</Button>}
      />
    );

  return (
    <Space direction="vertical" size={16} style={{ width: '100%' }}>
      <Alert
        type="info"
        showIcon
        message="历史事件统计口径"
        description="来源为全期 ad_event 聚合，花费沿用旧事件估计口径；数据截止时间未知。账户日资金请以单独的 Sandbox 快照为准。"
      />
      <Card title="历史事件统计（全期）" style={{ borderLeft: `3px solid ${ACCENTS.gsp}` }}>
        <div ref={nav.root}>
          <Table<AdReportRow>
            rowKey="adId"
            size="small"
            columns={md === false ? compactColumns : columns}
            dataSource={rows}
            pagination={false}
            scroll={md === false ? undefined : { x: 850 }}
          />
        </div>
      </Card>
      {rows.length > 0 ? (
        <>
          <CollapsibleCard
            title="曝光 / 点击 / 转化"
            icon={<BarChartOutlined />}
            accent={ACCENTS.recall}
          >
            <EBar
              categories={labels}
              series={[
                { name: '曝光', data: rows.map((r) => r.impressions) },
                { name: '点击', data: rows.map((r) => r.clicks) },
                { name: '转化', data: rows.map((r) => r.conversions) },
              ]}
            />
          </CollapsibleCard>
          <CollapsibleCard title="CTR / CVR (%)" icon={<LineChartOutlined />} accent={ACCENTS.rank}>
            <EBar
              categories={labels}
              yName="%"
              series={[
                { name: 'CTR%', data: rows.map((r) => rate(r, 'ctr')) },
                { name: 'CVR%', data: rows.map((r) => rate(r, 'cvr')) },
              ]}
            />
          </CollapsibleCard>
        </>
      ) : null}
    </Space>
  );
}
