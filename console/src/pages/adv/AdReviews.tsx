import { useQuery } from '@tanstack/react-query';
import { Alert, Button, Card, Input, Select, Space, Spin, Typography } from 'antd';
import { Link, useSearchParams } from 'react-router-dom';
import { reviewQueue } from '../../api/reviews';
import type { ExposureIdentity } from '../../api/exposure';
import PageHeader from '../../components/PageHeader';
import ScopedPanel from '../../components/ScopedPanel';
import { ReviewStatusTag } from '../../components/adv/statusTags';
import { useCatalogOrigin } from '../../components/adv/useCatalogOrigin';

export default function AdReviews() {
  return (
    <ScopedPanel role="ADVERTISER">
      {(identity) => <Queue key={identity.epoch} identity={identity} />}
    </ScopedPanel>
  );
}

function Queue({ identity }: { identity: ExposureIdentity }) {
  const [search, setSearch] = useSearchParams();
  const status = search.get('status') ?? 'pending_review';
  const owner = search.get('owner') ?? '';
  const from = search.get('from') ?? '';
  const cursor = search.get('cursor') ?? '';
  const filters = {
    status,
    ...(owner && { owner }),
    ...(from && { from: from + 'T00:00:00Z' }),
    ...(cursor && { cursor }),
  };
  const q = useQuery({
    queryKey: ['reviews', identity.scope, identity.epoch, filters],
    queryFn: ({ signal }) => reviewQueue(identity, signal, filters),
    retry: false,
    gcTime: 0,
    refetchOnWindowFocus: 'always',
  });
  const nav = useCatalogOrigin(q.isSuccess && !q.isFetching);
  return (
    <div ref={nav.root} className="ad-work">
      <PageHeader
        title="广告审核"
        description="仅列出有权查看的账户。核对最新创意后，在详情页处理待审核广告。"
      />
      <Card size="small">
        <form
          className="ad-controls"
          key={search.toString()}
          onSubmit={(e) => {
            e.preventDefault();
            const form = new FormData(e.currentTarget);
            const next = new URLSearchParams({ status });
            for (const key of ['owner', 'from']) {
              const value = String(form.get(key) ?? '').trim();
              if (value) next.set(key, value);
            }
            setSearch(next);
          }}
        >
          <label>
            账户编号
            <Input
              name="owner"
              inputMode="numeric"
              pattern="[1-9][0-9]{0,18}"
              defaultValue={owner}
              placeholder="全部授权账户"
            />
          </label>
          <label>
            更新起日（UTC）
            <Input type="date" name="from" defaultValue={from} />
          </label>
          <Button type="primary" htmlType="submit">
            筛选
          </Button>
          <Button onClick={() => setSearch({})}>重置</Button>
        </form>
      </Card>
      <Space wrap>
        <Select
          aria-label="审核状态"
          value={status}
          onChange={(value) => {
            const p = new URLSearchParams(search);
            p.set('status', value);
            p.delete('cursor');
            setSearch(p);
          }}
          options={[
            { label: '待审核', value: 'pending_review' },
            { label: '已通过', value: 'approved' },
            { label: '已驳回', value: 'rejected' },
          ]}
        />
        <Button onClick={() => q.refetch()} loading={q.isFetching}>
          刷新队列
        </Button>
        {cursor && (
          <Button
            onClick={() => {
              const p = new URLSearchParams(search);
              p.delete('cursor');
              setSearch(p);
            }}
          >
            回到首批
          </Button>
        )}
      </Space>
      {q.isError ? (
        <Alert type="warning" message="无法读取审核队列，请核对账户、审核权限和目录状态" />
      ) : q.isFetching ? (
        <Spin />
      ) : q.data?.items.length ? (
        q.data.items.map((r) => (
          <Card size="small" key={r.adId} data-row-key={r.adId}>
            <div className="ad-review-row">
              <div>
                <ReviewStatusTag status={r.status} />
                <Typography.Text strong>{r.title || '未命名广告'}</Typography.Text>
                <div>
                  账户 #{r.advertiserId} · 广告 #{r.adId} · 版本 {r.version}
                </div>
                <Typography.Text type="secondary">
                  {r.reason || '暂无审核说明'} ·{' '}
                  {new Date(r.changedAt).toISOString().slice(0, 16).replace('T', ' ') + ' UTC'}
                </Typography.Text>
              </div>
              <Link {...nav.origin(r.adId)} to={'/advertiser/ad/' + r.adId}>
                核对详情
              </Link>
            </div>
          </Card>
        ))
      ) : (
        <Alert type="info" message="当前范围没有更多广告" />
      )}
      {q.isSuccess && q.data.nextCursor && (
        <Button
          onClick={() => {
            const p = new URLSearchParams(search);
            p.set('cursor', q.data.nextCursor!);
            setSearch(p);
          }}
        >
          下一批
        </Button>
      )}
    </div>
  );
}
