import { useEffect, useRef } from 'react';
import { Button, Input, Select, Space, Typography } from 'antd';
import { useLocation, useSearchParams } from 'react-router-dom';
import type { AdView, AdvertiserView } from '../../api/types';
import { onExposureRevoked } from '../../exposure/identity';

const states = [
  { value: '', label: '全部状态' },
  { value: 'active', label: '启用' },
  { value: 'paused', label: '暂停' },
];
const reviews = [
  { value: '', label: '全部审核' },
  { value: 'pending_review', label: '待审核' },
  { value: 'approved', label: '审核通过' },
  { value: 'rejected', label: '已驳回' },
  { value: 'unknown', label: '审核未知' },
];
let returning: { key: string; id: string } | undefined;
onExposureRevoked(() => {
  returning = undefined;
});

/** 过滤只覆盖服务端返回的授权集合。URL 保留条件，行定位只在当前会话内存保留。 */
export function useCatalogList<T extends AdView | AdvertiserView>(
  data: T[] | undefined,
  ads: boolean,
) {
  const [search, setSearch] = useSearchParams();
  const location = useLocation();
  const root = useRef<HTMLDivElement>(null);
  const text = search.get('q') ?? '';
  const status = search.get('status') ?? '';
  const review = ads ? (search.get('review') ?? '') : '';
  const keyword = text.trim().toLowerCase();
  const rows = (data ?? []).filter((r) => {
    const id = 'adId' in r ? r.adId : r.advertiserId;
    const name = 'adId' in r ? r.title : r.name;
    const decision =
      'adId' in r && reviews.some((x) => x.value && x.value === r.reviewStatus)
        ? r.reviewStatus
        : 'unknown';
    return (
      (!keyword || id === keyword || name?.toLowerCase().includes(keyword)) &&
      (!status || r.status === status) &&
      (!review || decision === review)
    );
  });
  const raw = Number(search.get('page'));
  const current = Math.min(
    Number.isSafeInteger(raw) && raw > 0 ? raw : 1,
    Math.max(1, Math.ceil(rows.length / 10)),
  );
  const change = (key: string, v: string) => {
    const next = new URLSearchParams(search);
    if (key !== 'page') next.delete('page');
    if (v) next.set(key, v);
    else next.delete(key);
    setSearch(next, { replace: true });
  };
  useEffect(() => {
    if (!data) return;
    if (search.has('page') && raw !== current) {
      const next = new URLSearchParams(search);
      next.set('page', String(current));
      setSearch(next, { replace: true });
    }
    if (returning?.key === location.key) {
      const id = returning.id;
      returning = undefined;
      const row = root.current?.querySelector<HTMLAnchorElement>(`[data-row-key="${id}"] a`);
      (row ?? root.current?.querySelector('input'))?.focus();
    }
  }, [data, location.key, current, raw, search, setSearch]);
  const origin = (id: string) => ({
    state: { catalog: location.pathname },
    onClick: () => {
      returning = { key: location.key, id };
    },
  });
  const toolbar = (
    <div className="catalog-filter">
      <Space wrap>
        <Input
          aria-label="查找记录"
          allowClear
          placeholder={ads ? '标题或完整广告 ID' : '名称或完整广告主 ID'}
          value={text}
          onChange={(e) => change('q', e.target.value)}
        />
        <Select
          aria-label="启停状态"
          value={status}
          options={ads ? states : [...states, { value: 'over_budget', label: '超预算' }]}
          onChange={(v) => change('status', v)}
        />
        {ads && (
          <Select
            aria-label="审核状态"
            value={review}
            options={reviews}
            onChange={(v) => change('review', v)}
          />
        )}
        <Button
          onClick={() => setSearch({}, { replace: true })}
          disabled={!text && !status && !review && current === 1}
        >
          重置
        </Button>
        <Typography.Text type="secondary">
          {data ? `本次读取 ${data.length} 条 · 匹配 ${rows.length} 条` : '读取中…'}
        </Typography.Text>
      </Space>
    </div>
  );
  return {
    root,
    origin,
    rows,
    toolbar,
    pagination: {
      pageSize: 10,
      current,
      showSizeChanger: false,
      hideOnSinglePage: true,
      onChange: (page: number) => change('page', String(page)),
    },
  };
}
