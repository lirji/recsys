import ProfileHistory from '../business/ProfileHistory';
import { features } from '../../config/features';
import { useEffect, useMemo, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import {
  Alert,
  Badge,
  Button,
  Card,
  Descriptions,
  Empty,
  InputNumber,
  Space,
  Table,
  Tag,
  Typography,
} from 'antd';
import { UserOutlined } from '@ant-design/icons';
import { useSearchParams } from 'react-router-dom';
import ItemMetaNotice from '../../components/explain/ItemMetaNotice';
import { queryKeys } from '../../api/queryKeys';
import { getUserProfile } from '../../api/user360';
import { getInterests } from '../../api/user';
import { toApiError } from '../../api/client';
import { formatError } from '../../api/errors';
import { useGlobalUser } from '../../hooks/useGlobalUser';
import { useItemMeta } from '../../hooks/useItemMeta';
import PageHeader from '../../components/PageHeader';
import StatCard from '../../components/StatCard';
import { ChartSkeleton } from '../../components/Skeletons';
import { ACCENTS } from '../../theme/tokens';
import type { UserBehaviorRow, UserProfileSection } from '../../api/types';

const SECTION_LABELS: Record<UserProfileSection, string> = {
  profile: '静态画像',
  embedding: '用户向量',
  actions: '行为统计',
  categories: '交互类目',
  buckets: 'A/B 分桶',
  recent: '近期行为',
  realtime: '实时态',
};

const fmtTs = (ms: number) => (ms ? new Date(ms).toLocaleString() : '—');

export default function User360() {
  const { userId, setUserId } = useGlobalUser();
  const [search, setSearch] = useSearchParams();
  const raw = search.get('userId') ?? '';
  const fromUrl = /^[1-9]\d*$/.test(raw) ? Number(raw) : NaN;
  const linked = Number.isSafeInteger(fromUrl) ? fromUrl : undefined;
  const [uid, setUid] = useState<number | null>(linked ?? userId);
  const [applied, setApplied] = useState(linked ?? userId);

  // 同一路由下的命令面板和历史导航也要更新对象。仅更换查询参数时应用深链。
  useEffect(() => {
    if (linked === undefined) return;
    setUid(linked);
    setApplied(linked);
    if (linked !== userId) setUserId(linked);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [linked]);

  const query = useQuery({
    queryKey: queryKeys.user360(applied),
    queryFn: () => getUserProfile(applied),
  });
  const interests = useQuery({
    queryKey: queryKeys.interests(applied),
    queryFn: () => getInterests(applied),
    retry: false,
  });

  const view = query.data;
  const failed = (section: UserProfileSection) =>
    Object.prototype.hasOwnProperty.call(view?.errors ?? {}, section) ||
    (section === 'realtime' && !!view && !view.realtime.available);
  const failedSections = (Object.keys(SECTION_LABELS) as UserProfileSection[]).filter(failed);
  const behaviorIds = view?.recentBehavior.map((b) => b.itemId) ?? [];
  const seqIds = view?.realtime.recentSeqItems ?? [];
  const meta = useItemMeta([...behaviorIds, ...seqIds]);
  const itemMeta = meta.lookup;

  const columns = useMemo(
    () => [
      {
        title: '物品',
        dataIndex: 'itemId',
        render: (id: number) => {
          const m = itemMeta(id);
          return m?.title ? (
            <span>
              <Typography.Text strong>{m.title}</Typography.Text>{' '}
              <Typography.Text type="secondary" className="mono" style={{ fontSize: 12 }}>
                #{id}
              </Typography.Text>
            </span>
          ) : (
            <span className="mono">#{id}</span>
          );
        },
      },
      { title: '行为', dataIndex: 'action', render: (a: string) => <Tag>{a}</Tag> },
      { title: '场景', dataIndex: 'scene', render: (s: string | null) => s || '—' },
      {
        title: '分桶',
        dataIndex: 'bucket',
        render: (b: string | null) => (b ? <Tag color="geekblue">{b}</Tag> : '—'),
      },
      { title: '位次', dataIndex: 'position', render: (p: number | null) => (p == null ? '—' : p) },
      { title: '评分', dataIndex: 'value', render: (v: number | null) => (v == null ? '—' : v) },
      { title: '时间', dataIndex: 'ts', render: (ts: number) => fmtTs(ts) },
    ],
    [itemMeta],
  );

  const run = () => {
    if (uid === null || !Number.isSafeInteger(uid) || uid <= 0 || query.isFetching) return;
    if (uid === applied) {
      void query.refetch();
      void interests.refetch();
    }
    setApplied(uid);
    setUserId(uid);
    setSearch({ userId: String(uid) }, { replace: true });
  };

  return (
    <Space direction="vertical" size={16} style={{ width: '100%' }}>
      <PageHeader
        title="用户 360"
        accent={ACCENTS.rank}
        description="单用户全景:静态画像 + 行为聚合 + 向量存在性 + 在线实时态(Redis)。只读聚合,DB/Redis 挂则对应部分降级。"
      />
      <Card size="small" variant="borderless">
        <Space wrap>
          <span>userId</span>
          <InputNumber
            aria-label="查询用户"
            precision={0}
            max={Number.MAX_SAFE_INTEGER}
            min={1}
            value={uid}
            onChange={(v) => setUid(v)}
            onPressEnter={run}
          />
          <Button
            type="primary"
            icon={<UserOutlined />}
            loading={query.isFetching}
            disabled={uid === null}
            onClick={run}
          >
            查询
          </Button>
        </Space>
      </Card>

      {features.business && <ProfileHistory key={applied} id={applied} />}
      <Typography.Text type="secondary">
        当前查询 · 用户 {applied}
        {uid !== applied && '（输入尚未应用）'}
      </Typography.Text>
      {!query.isError && <ItemMetaNotice meta={meta} />}
      {view && !query.isError && failedSections.length > 0 && (
        <Alert
          type="warning"
          showIcon
          message="部分信息暂时不可读取"
          description={
            <Space direction="vertical" size={2}>
              {failedSections.map((section) => (
                <div key={section}>
                  {SECTION_LABELS[section]} ·{' '}
                  {formatError(
                    section === 'realtime'
                      ? 'CONSOLE_USER_REALTIME_UNAVAILABLE'
                      : 'CONSOLE_USER_DATA_UNAVAILABLE',
                  )}
                </div>
              ))}
            </Space>
          }
        />
      )}
      {query.isError ? (
        <Alert type="error" showIcon message={toApiError(query.error).message} />
      ) : query.isFetching && !view ? (
        <ChartSkeleton height={320} />
      ) : !view ? null : view.exists === false ? (
        <Card>
          <Empty description={`用户 ${applied} 无画像与行为记录(未知用户)`} />
        </Card>
      ) : (
        <>
          <div
            style={{
              display: 'grid',
              gridTemplateColumns: 'repeat(auto-fit,minmax(180px,1fr))',
              gap: 12,
            }}
          >
            <StatCard
              title="交互总数"
              value={failed('actions') ? '未知' : (view.stats.totalInteractions ?? '未知')}
              accent={ACCENTS.recall}
            />
            <StatCard
              title="交互类目数"
              value={failed('categories') ? '未知' : (view.stats.distinctCategories ?? '未知')}
              accent={ACCENTS.rank}
            />
            <StatCard
              title="已看物品(seen)"
              value={failed('realtime') ? '未知' : (view.realtime.seenCount ?? '未知')}
              accent={ACCENTS.rerank}
            />
            <StatCard
              title="用户向量"
              value={
                failed('embedding') || view.hasEmbedding == null
                  ? '未知'
                  : view.hasEmbedding
                    ? '已就绪'
                    : '缺失'
              }
              valueColor={view.hasEmbedding ? ACCENTS.gsp : ACCENTS.warn}
              accent={ACCENTS.gsp}
            />
          </div>

          <Card title="画像与实时态" size="small">
            <Descriptions column={{ xs: 1, sm: 2 }} size="small" bordered>
              <Descriptions.Item label="画像更新时间">
                {failed('profile') ? '未知' : fmtTs(view.profileUpdatedAt ?? 0)}
              </Descriptions.Item>
              <Descriptions.Item label="结果缓存(cache:rec)">
                {failed('realtime') || view.realtime.recCached == null ? (
                  <Tag>未知</Tag>
                ) : view.realtime.recCached ? (
                  <Tag color="green">已缓存</Tag>
                ) : (
                  <Tag>无</Tag>
                )}
              </Descriptions.Item>
              <Descriptions.Item label="A/B 分桶">
                {failed('buckets')
                  ? '未知'
                  : view.stats.bucketsSeen.length
                    ? view.stats.bucketsSeen.map((b) => (
                        <Tag key={b} color="geekblue">
                          {b}
                        </Tag>
                      ))
                    : '—'}
              </Descriptions.Item>
              <Descriptions.Item label="行为分布">
                {failed('actions')
                  ? '未知'
                  : Object.entries(view.stats.actionCounts).map(([a, c]) => (
                      <Tag key={a}>
                        {a}: {c}
                      </Tag>
                    ))}
              </Descriptions.Item>
              <Descriptions.Item label="实时类目偏好(rt:user)" span={2}>
                <Badge
                  status={view.realtime.available ? 'success' : 'default'}
                  text={view.realtime.available ? 'Redis 在线' : '实时态未知'}
                />
                <div style={{ marginTop: 6 }}>
                  {failed('realtime') ? (
                    <Typography.Text type="secondary">未知</Typography.Text>
                  ) : Object.keys(view.realtime.rtCategoryPrefs).length ? (
                    Object.entries(view.realtime.rtCategoryPrefs)
                      .sort((a, b) => b[1] - a[1])
                      .map(([cat, cnt]) => (
                        <Tag key={cat} color="cyan">
                          {cat}: {cnt}
                        </Tag>
                      ))
                  ) : (
                    <Typography.Text type="secondary">无实时偏好</Typography.Text>
                  )}
                </div>
              </Descriptions.Item>
              <Descriptions.Item label="兴趣画像(rec-engine)" span={2}>
                {interests.isPending ? (
                  <Typography.Text type="secondary">加载中</Typography.Text>
                ) : interests.isError ? (
                  <Typography.Text type="danger">
                    {toApiError(interests.error).message}
                  </Typography.Text>
                ) : interests.data?.categories?.length ? (
                  interests.data.categories.map((c) => (
                    <Tag key={c} color="purple">
                      {c}
                    </Tag>
                  ))
                ) : (
                  <Typography.Text type="secondary">无</Typography.Text>
                )}
              </Descriptions.Item>
            </Descriptions>
          </Card>

          {view.profileJson ? (
            <Card title="app_user.profile" size="small">
              <Typography.Paragraph>
                <pre className="mono" style={{ margin: 0, whiteSpace: 'pre-wrap' }}>
                  {prettyJson(view.profileJson)}
                </pre>
              </Typography.Paragraph>
            </Card>
          ) : null}

          <Card
            title={`近期行为(${failed('recent') ? '未知' : view.recentBehavior.length})`}
            size="small"
          >
            {failed('recent') ? (
              <Typography.Text type="secondary">未知</Typography.Text>
            ) : (
              <Table<UserBehaviorRow>
                size="small"
                dataSource={view.recentBehavior.map((row, index) => ({
                  ...row,
                  key: `${row.itemId}-${row.ts}-${index}`,
                }))}
                columns={columns}
                pagination={{ pageSize: 10, size: 'small' }}
                scroll={{ x: 720 }}
              />
            )}
          </Card>
        </>
      )}
    </Space>
  );
}

function prettyJson(s: string): string {
  try {
    return JSON.stringify(JSON.parse(s), null, 2);
  } catch {
    return s;
  }
}
