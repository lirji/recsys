import { useLayoutEffect, useRef, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { Alert, Button, Card, Input, Space, Spin, Table, Typography } from 'antd';
import { Link, useSearchParams } from 'react-router-dom';
import { array, bool, identifier, object, requireData, text } from '../../api/contract';
import { count, id, read, type Scope } from '../../api/pilot';
import { useCatalogOrigin } from '../../components/adv/useCatalogOrigin';

const iso = (days: number) => new Date(Date.now() - days * 86400000).toISOString().slice(0, 10);
type Filters = { start: string; end: string; ad?: string };
function parse(raw: unknown, owner: string, f: Filters) {
  const r = object(raw);
  requireData(id(r.owner) === owner && r.currency === 'CNY' && r.traffic === 'ISOLATED');
  const batch = identifier(r.batch);
  requireData(/^[a-zA-Z0-9][a-zA-Z0-9_-]{0,63}$/.test(batch));
  const seen = new Set<string>();
  const rows = array(r.rows, 1000).map((v) => {
    const x = object(v),
      day = text(x.day, 10),
      adId = id(x.adId),
      postedFen = text(x.postedFen, 20);
    requireData(
      /^\d{4}-\d{2}-\d{2}$/.test(day) &&
        day >= f.start &&
        day <= f.end &&
        (!f.ad || adId === f.ad) &&
        /^-?\d+$/.test(postedFen) &&
        !seen.has(day + '/' + adId),
    );
    seen.add(day + '/' + adId);
    return {
      day,
      adId,
      impressions: count(x.impressions),
      clicks: count(x.clicks),
      conversions: count(x.conversions),
      postedFen,
      pendingFen: count(x.pendingFen),
    };
  });
  return { batch, rows, canExport: bool(r.canExport) };
}
type Day = ReturnType<typeof parse>['rows'][number];
const sum = (rows: Day[], key: keyof Day) =>
  rows.reduce((s, r) => s + BigInt(r[key]), 0n).toString();
export function AccountDrill({ day }: { day?: string }) {
  const [owner, setOwner] = useState('');
  return (
    <div className="ad-controls">
      <label>
        隔离账户编号
        <Input value={owner} onChange={(e) => setOwner(e.target.value)} inputMode="numeric" />
      </label>
      {/^[1-9]\d{0,18}$/.test(owner) && BigInt(owner) <= 9223372036854775807n && (
        <Link
          to={
            '/advertiser/' +
            owner +
            '/report' +
            (day ? '?budgetDate=' + encodeURIComponent(day) : '')
          }
        >
          核对{day}隔离账务（CNY）
        </Link>
      )}
    </div>
  );
}

export default function DailyReport({ scope }: { scope: Scope }) {
  const [params, setParams] = useSearchParams();
  const initial = params.get('budgetDate') || iso(1);
  const f: Filters = {
    start: params.get('start') || initial,
    end: params.get('end') || initial,
    ad: params.get('ad') || undefined,
  };
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const downloading = useRef<AbortController>();
  useLayoutEffect(() => {
    setBusy(false);
    return () => {
      downloading.current?.abort();
      downloading.current = undefined;
    };
  }, [scope.owner, scope.identity.epoch, f.start, f.end, f.ad]);
  const { owner, identity } = scope;
  const load = (signal?: AbortSignal, download?: string) =>
    read(scope, 'daily-report', (v) => parse(v, owner, f), signal, { ...f, download });
  const q = useQuery({
    queryKey: ['daily', identity.scope, identity.epoch, owner, f],
    queryFn: ({ signal }) => load(signal),
    retry: false,
    gcTime: 0,
    refetchOnWindowFocus: 'always',
  });
  const nav = useCatalogOrigin(q.isSuccess && !q.isFetching);
  function apply(start: string, end: string, ad?: string) {
    if (!start || !end || start > end || Date.parse(end) - Date.parse(start) > 30 * 86400000) {
      setError('选择连续的 1 至 31 个 UTC 业务日');
      return;
    }
    setError('');
    setParams({ start, end, ...(ad && { ad }), ...(start === end && { budgetDate: start }) });
  }
  const data = q.isSuccess && !q.isFetching ? q.data : null;
  async function download() {
    if (!data?.canExport || busy || downloading.current) return;
    const controller = new AbortController();
    downloading.current = controller;
    setBusy(true);
    setError('');
    try {
      const fresh = await load(controller.signal, data.batch);
      if (controller.signal.aborted) return;
      requireData(
        fresh.canExport &&
          fresh.batch === data.batch &&
          JSON.stringify(fresh.rows) === JSON.stringify(data.rows),
      );
      const lines = fresh.rows.map((r) =>
        [
          owner,
          fresh.batch,
          r.day,
          r.adId,
          'CNY',
          r.impressions,
          r.clicks,
          r.conversions,
          r.postedFen,
          r.pendingFen,
        ].join(','),
      );
      const url = URL.createObjectURL(
        new Blob(
          [
            '\ufeff账户,隔离批次,UTC日期,广告,币种,曝光,点击,转化,入账净额分,未决分\r\n' +
              lines.join('\r\n'),
          ],
          { type: 'text/csv;charset=utf-8' },
        ),
      );
      const a = document.createElement('a');
      a.href = url;
      a.download = 'isolated-' + owner + '-' + f.start + '.csv';
      a.click();
      setTimeout(() => URL.revokeObjectURL(url), 0);
    } catch {
      if (!controller.signal.aborted) setError('未能核对权限或批次，下载已取消');
    } finally {
      if (downloading.current === controller) {
        downloading.current = undefined;
        setBusy(false);
      }
    }
  }
  const rows = data?.rows ?? [];
  const trend = Array.from(new Set(rows.map((r) => r.day)))
    .sort()
    .map((day) => {
      const group = rows.filter((r) => r.day === day);
      return { day, posted: sum(group, 'postedFen'), pending: sum(group, 'pendingFen') };
    });
  return (
    <Card title="隔离日账 · CNY">
      <div ref={nav.root} className="ad-work">
        <Typography.Text>
          账户 #{owner} · UTC · 仅显示有记录的日期。入账净额已含冲正，未决义务单列。正式收入不可用。
        </Typography.Text>
        <Space wrap>
          {[1, 7, 30].map((n) => (
            <Button key={n} onClick={() => apply(iso(n), iso(1), f.ad)}>
              {n === 1 ? '昨日' : '近 ' + n + ' 天'}
            </Button>
          ))}
        </Space>
        <form
          className="ad-controls"
          key={JSON.stringify(f)}
          onSubmit={(e) => {
            e.preventDefault();
            const fd = new FormData(e.currentTarget);
            apply(
              String(fd.get('start')),
              String(fd.get('end')),
              String(fd.get('ad')) || undefined,
            );
          }}
        >
          <label>
            开始日期
            <Input type="date" name="start" required defaultValue={f.start} />
          </label>
          <label>
            结束日期
            <Input type="date" name="end" required defaultValue={f.end} />
          </label>
          <label>
            广告编号
            <Input
              name="ad"
              pattern="[1-9][0-9]{0,18}"
              inputMode="numeric"
              defaultValue={f.ad}
              placeholder="全部广告"
            />
          </label>
          <Button type="primary" htmlType="submit">
            查询日账
          </Button>
        </form>
        {error && <Alert type="warning" message={error} />}
        {q.isError ? (
          <Alert
            type="warning"
            message="日账不可用，请检查授权或缩小范围至 31 天、1000 行以内"
            action={<Button onClick={() => q.refetch()}>重试</Button>}
          />
        ) : !data ? (
          <Spin />
        ) : !rows.length ? (
          <Alert type="info" message="该范围暂无隔离明细，不能推断为零" />
        ) : (
          <>
            <strong>
              批次 {data.batch} · {f.start} 至 {f.end} · {f.ad ? '广告 #' + f.ad : '全部广告'}
            </strong>
            <div>
              入账净额 {sum(rows, 'postedFen')} 分 · 未决 {sum(rows, 'pendingFen')} 分
            </div>
            <details open>
              <summary>每日趋势（分）</summary>
              {trend.map((t) => (
                <div key={t.day}>
                  {t.day} · 入账 {t.posted} · 未决 {t.pending}
                </div>
              ))}
            </details>
            <Table
              size="small"
              rowKey={(r) => r.day + '/' + r.adId}
              dataSource={rows}
              pagination={{ pageSize: 10, showSizeChanger: false }}
              scroll={{ x: 'max-content' }}
              columns={[
                {
                  title: 'UTC 日期',
                  dataIndex: 'day',
                  sorter: (a, b) => a.day.localeCompare(b.day),
                },
                {
                  title: '广告',
                  render: (_, r) => (
                    <Link {...nav.origin(r.day + '/' + r.adId)} to={'/advertiser/ad/' + r.adId}>
                      #{r.adId}
                    </Link>
                  ),
                },
                ...(
                  ['impressions', 'clicks', 'conversions', 'postedFen', 'pendingFen'] as const
                ).map((k, i) => ({
                  title: ['曝光', '点击', '转化', '入账（分）', '未决（分）'][i],
                  align: 'right' as const,
                  dataIndex: k,
                  sorter: (a: Day, b: Day) => Number(BigInt(a[k]) - BigInt(b[k])),
                })),
              ]}
            />
            {data.canExport && (
              <Button loading={busy} onClick={download}>
                导出当前筛选（CSV）
              </Button>
            )}
          </>
        )}
      </div>
    </Card>
  );
}
