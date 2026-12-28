import { useCallback, useEffect, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { features } from '../../config/features';
import { toApiError } from '../../api/errors';
import type { ReadPage } from '../../api/catalogPages';
import { onExposureRevoked } from '../../exposure/identity';
import { useScopedIdentity } from '../../hooks/useScopedIdentity';
import type { useAdvertiserPermissions } from '../../hooks/useAdvertiserPermissions';
import CursorButtons from '../CursorButtons';
import { Alert, Button, Grid, Input, Select, Space, Typography } from 'antd';
import { useLocation, useSearchParams } from 'react-router-dom';
import type { AdView, AdvertiserView } from '../../api/types';
import { useCatalogOrigin } from './useCatalogOrigin';

// 历史只存索引，服务端游标不进地址或持久化缓存。身份切换或刷新文档后回到第一批。
const pages = new Map<string, { key: string; stack: string[] }>();
onExposureRevoked(() => pages.clear());
let pageId = 0;

const firstBatch: string[] = [];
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
/** 过滤只覆盖服务端返回的授权集合。URL 保留条件，行定位只在当前会话内存保留。 */
export function useCatalogList<T extends AdView | AdvertiserView>(
  key: readonly string[],
  readAll: () => Promise<T[]>,
  readPage: ReadPage<T>,
  access: ReturnType<typeof useAdvertiserPermissions>,
) {
  const [search, setSearch] = useSearchParams();
  const location = useLocation();
  const { md } = Grid.useBreakpoint();
  const ads = access.advertiserId !== undefined;
  const remote = features.catalogPages;
  const text = search.get('q') ?? '';
  const status = search.get('status') ?? '';
  const review = ads ? (search.get('review') ?? '') : '';
  const keyword = text.trim().toLowerCase();
  const normalized = JSON.stringify([key, text, status, review]);
  const saved = pages.get(location.state?.catalogBatch);
  const stack = saved?.key === normalized ? saved.stack : firstBatch;
  const cursor = stack[stack.length - 1];
  const [settled, setSettled] = useState(text);
  useEffect(() => {
    if (!remote || settled === text) return;
    const timer = setTimeout(() => setSettled(text), 250);
    return () => clearTimeout(timer);
  }, [remote, settled, text]);
  const legacy = useQuery({ queryKey: key, queryFn: readAll, enabled: !remote });
  const { identity, failed, retry } = useScopedIdentity('ADVERTISER', remote && access.canRead);
  const filter = {
    q: text.trim() || undefined,
    status: status || undefined,
    review: review || undefined,
    cursor,
  };
  const allowed = remote && access.canRead && !!identity && settled === text;
  const page = useQuery({
    queryKey: [...key, 'page', identity, filter],
    queryFn: ({ signal }) => readPage(filter, identity!, signal),
    enabled: allowed,
    retry: false,
    gcTime: 0,
    staleTime: 0,
  });
  const data = remote
    ? allowed && page.isSuccess
      ? page.data.items
      : undefined
    : legacy.isError
      ? undefined
      : legacy.data;
  const nav = useCatalogOrigin(!!data && md !== undefined);
  const rows = remote
    ? (data ?? [])
    : (data ?? []).filter((r) => {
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
    setSearch(next, { replace: true, state: { ...location.state, catalogBatch: undefined } });
  };
  const turn = useCallback(
    (batch: string[]) => {
      const token = location.key + ':' + ++pageId;
      if (batch.length) pages.set(token, { key: normalized, stack: batch });
      if (pages.size > 32) pages.delete(pages.keys().next().value!);
      const params = new URLSearchParams(search);
      params.delete('page');
      setSearch(params, {
        replace: true,
        state: { ...location.state, catalogBatch: batch.length ? token : undefined },
      });
    },
    [normalized, search, setSearch, location],
  );
  useEffect(() => {
    if (remote && cursor && data?.length === 0 && !page.isFetching) turn(stack.slice(0, -1));
  }, [remote, cursor, data, page.isFetching, turn, stack]);
  useEffect(() => {
    if (!data || remote) return;
    if (search.has('page') && raw !== current) {
      const next = new URLSearchParams(search);
      next.set('page', String(current));
      setSearch(next, { replace: true, state: location.state });
    }
  }, [data, remote, location.state, current, raw, search, setSearch]);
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
          onClick={() =>
            setSearch({}, { replace: true, state: { ...location.state, catalogBatch: undefined } })
          }
          disabled={!text && !status && !review && current === 1 && !cursor}
        >
          重置
        </Button>
        <Typography.Text type="secondary">
          {remote
            ? data
              ? `授权范围内 · 本批 ${data.length} 条`
              : failed || access.query.isError || page.isError
                ? '无法读取'
                : '读取中…'
            : data
              ? `本次读取 ${data.length} 条 · 匹配 ${rows.length} 条`
              : '读取中…'}
        </Typography.Text>
      </Space>
    </div>
  );
  const query = remote ? page : legacy;
  const error =
    remote && failed ? (
      <Alert
        type="warning"
        message="无法确认当前身份"
        action={<Button onClick={retry}>重新确认身份</Button>}
      />
    ) : query.isError && (!remote || allowed) ? (
      <Alert
        type="error"
        showIcon
        message={toApiError(query.error).message}
        action={
          <Space wrap>
            <Button onClick={() => void query.refetch()}>重试</Button>
            {remote && cursor && <Button onClick={() => turn([])}>回到首批</Button>}
          </Space>
        }
      />
    ) : null;
  return {
    ...nav,
    error,
    loading: remote ? !data && !access.query.isError && !error : legacy.isLoading,
    footer: remote && data && (
      <CursorButtons label="目录" stack={stack} next={page.data?.nextCursor} onChange={turn} />
    ),
    compact: md === false,
    rows,
    toolbar,
    pagination: remote
      ? (false as const)
      : {
          pageSize: 10,
          current,
          showSizeChanger: false,
          hideOnSinglePage: true,
          onChange: (page: number) => change('page', String(page)),
        },
  };
}
