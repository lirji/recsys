import {
  Alert,
  Button,
  Card,
  Descriptions,
  Empty,
  Input,
  Space,
  Spin,
  Table,
  Tag,
  Typography,
} from 'antd';
import { useState } from 'react';
import { Link, useLocation, useNavigate, useParams } from 'react-router-dom';
import { useSessionValue } from '../../hooks/useSessionValue';
import { useCatalogOrigin } from '../../components/adv/useCatalogOrigin';
import PageHeader from '../../components/PageHeader';
import { AccountDrill } from '../adv/DailyReport';
import { features } from '../../config/features';
import { useRead, type Access, type Row, type Page, type Filter } from './api';
import CatalogActions from './CatalogActions';

const titles: Filter = {
  dashboard: '业务驾驶舱',
  events: '行为事件',
  audit: '操作审计',
  items: '物料管理',
  users: '用户画像',
};
const names: Filter = {
  date: '日期',
  scene: '场景',
  type: '事件类型',
  request: '请求号',
  itemId: '物料',
  userId: '用户',
  status: '状态',
  id: '编号',
  actor: '操作者',
  action: '动作',
  resourceId: '资源',
  title: '标题',
  tags: '标签',
  category: '分类',
  vector: '向量',
  categories: '兴趣',
  cold: '冷启动',
  activity: '行为次数',
  time: '发生时间',
  before: '原版本',
  version: '版本',
  state: '结果',
  domain: '领域',
  recall: '召回来源',
  index: '索引同步',
  model: '特征版本',
  description: '简介',
  recommend: '推荐请求',
  search: '搜索请求',
  visible: '有效曝光',
  ctr: '点击率 CTR',
  cvr: '转化率 CVR',
  from: '起始 UTC',
  to: '结束 UTC',
};
const filters: Record<string, string[]> = {
  dashboard: ['date', 'scene'],
  events: ['date', 'scene', 'type', 'request', 'userId', 'itemId', 'status', 'from', 'to'],
  audit: ['date', 'actor', 'resourceId', 'action', 'id', 'from', 'to'],
  users: ['id', 'categories', 'activity', 'cold'],
  items: ['id', 'title', 'category', 'tags', 'status', 'vector'],
};
const fields: Record<string, string[]> = {
  dashboard: ['id', 'recommend', 'search', 'visible', 'ctr', 'cvr'],
  events: ['type', 'status', 'time', 'scene', 'userId', 'itemId', 'request', 'recall'],
  audit: ['action', 'resourceId', 'actor', 'time', 'before', 'version', 'state', 'domain', 'id'],
  users: ['id', 'categories', 'activity', 'cold', 'time'],
  items: ['title', 'id', 'category', 'tags', 'status', 'vector', 'index'],
};
function compare(now: Row, base: Row, key: string) {
  if (!base || now.reason || base.reason) return '缺少覆盖';
  if (now.ctr === '未成熟' || base.ctr === '未成熟') return '未成熟';
  const a = Number.parseFloat(now[key]),
    b = Number.parseFloat(base[key]);
  if (!Number.isFinite(a) || !Number.isFinite(b)) return '无样本';
  if (!b) return '基期为零';
  const diff = (100 * (a - b)) / b;
  return (diff > 0 ? '+' : '') + diff.toFixed(1) + '%';
}
function value(r: Row, k: string) {
  const v = r[k];
  return Array.isArray(v) ? v.join('、') || '未设置' : v || '未知';
}
function Back({ source }: { source?: string }) {
  const go = useNavigate();
  return source ? <Button onClick={() => go(-1)}>返回上页</Button> : null;
}
export default function Business() {
  const { pathname } = useLocation();
  const { id } = useParams();
  const kind = pathname.split('/')[1];
  const access = useRead<Access>('access');
  if (access.isError)
    return (
      <Alert
        type="error"
        message="权限核验失败"
        action={<Button onClick={() => access.refetch()}>重试</Button>}
      />
    );
  if (!access.data) return <Spin />;
  if (!access.data.areas.includes(kind === 'dashboard' ? 'events' : kind))
    return <Alert type="warning" message="当前身份没有查看权限" />;
  return id ? (
    <Detail id={id} access={access.data} />
  ) : (
    <ListPage kind={kind} access={access.data} />
  );
}
function ListPage({ kind, access }: { kind: string; access: Access }) {
  const location = useLocation();
  const dashboard = kind === 'dashboard';
  const initial: Filter = dashboard
    ? { date: new Date(Date.now() - 86400000).toISOString().slice(0, 10) }
    : Object.fromEntries(
        [...new URLSearchParams(location.search)].filter(([k]) =>
          ['date', 'scene', 'batch', 'itemId'].includes(k),
        ),
      );
  const [state, setState] = useSessionValue<{ filter: Filter; stack: string[] }>(
    'business:' + location.key,
    { filter: initial, stack: [] },
  );
  const { filter, stack } = state;
  const [draft, setDraft] = useState(filter);
  const cursor = stack[stack.length - 1];
  const items = kind === 'items';
  const query = useRead<Page>(
    dashboard ? 'analytics/overview' : items ? 'catalog/items' : kind + '/search',
    dashboard || items ? { ...filter, ...(cursor ? { cursor } : {}) } : {},
    dashboard || items ? undefined : { filter, cursor, limit: 20 },
  );
  const data =
    query.isSuccess && query.data.source === (dashboard ? 'events' : kind) ? query.data : undefined;
  const { root, origin, source } = useCatalogOrigin(!!data && !query.isFetching);
  const label = (k: string) =>
    k === 'id' && dashboard ? '日期' : k === 'id' && kind === 'audit' ? '命令号' : names[k];
  const link = (r: Row, k: string) => {
    const text = value(r, k);
    let target = '';
    const drill = new URLSearchParams();
    if (kind === 'events' && data?.batch) {
      drill.set('batch', data.batch);
      if (filter.date) drill.set('date', filter.date);
      if (filter.scene) drill.set('scene', filter.scene);
      if (k === 'userId' && r.itemId) drill.set('itemId', r.itemId);
    }
    if (k === 'id' && dashboard)
      target =
        '/events?' +
        new URLSearchParams({
          date: r.id,
          ...(filter.scene ? { scene: filter.scene } : {}),
          batch: data?.batch ?? '',
        });
    if (
      (k === 'userId' || (kind === 'users' && k === 'id')) &&
      Number.isSafeInteger(Number(text)) &&
      access.areas.includes('users')
    )
      target = '/user360?userId=' + text + (drill.size ? '&' + drill : '');
    if ((k === 'itemId' || (items && k === 'title')) && access.areas.includes('items'))
      target = '/items/' + (items ? r.id : text) + (drill.size ? '?' + drill : '');
    if (target && text !== '未知')
      return (
        <Link {...origin(r.id)} to={target}>
          {text}
        </Link>
      );
    return k === 'status' ? (
      <Tag color={['有效', '上架'].includes(text) ? 'success' : 'default'}>{text}</Tag>
    ) : (
      text
    );
  };
  const columns = fields[kind].map((k) => ({
    title: label(k),
    key: k,
    render: (_: unknown, r: Row) => link(r, k),
  }));
  const apply = (next: Filter) => {
    setDraft(next);
    setState({ filter: Object.fromEntries(Object.entries(next).filter(([, v]) => v)), stack: [] });
  };
  return (
    <div ref={root} className="pilot-stack">
      <PageHeader
        title={titles[kind]}
        description={
          dashboard
            ? '按 UTC 自然日核对授权事件。选择日期查看同一批次明细。'
            : kind === 'events'
              ? '业务交付与行为事实 · 时间区间含起点、不含终点'
              : kind === 'audit'
                ? '管理变更 · 操作者已脱敏，按原标识精确查询'
                : items
                  ? '以内容主库为准，索引进度单独核验。'
                  : '仅显示有权查看的用户。行为次数为零视为冷启动。'
        }
        extra={<Back source={source} />}
      />
      <Card size="small">
        <form
          className="business-filter"
          onSubmit={(e) => {
            e.preventDefault();
            if (!stack.length && JSON.stringify(filter) === JSON.stringify(draft))
              void query.refetch();
            else apply(draft);
          }}
        >
          {filters[kind].map((k) => (
            <label key={k}>
              {label(k)}
              <Input
                aria-label={label(k)}
                type={k === 'date' ? 'date' : 'text'}
                required={dashboard && k === 'date'}
                value={draft[k] ?? ''}
                onChange={(e) => setDraft({ ...draft, [k]: e.target.value })}
                allowClear={k !== 'date'}
              />
            </label>
          ))}
          <Space>
            <Button
              type="primary"
              htmlType="submit"
              loading={query.isFetching}
              disabled={query.isFetching}
            >
              查询
            </Button>
            <Button onClick={() => apply(dashboard ? initial : {})}>重置</Button>
          </Space>
        </form>
      </Card>
      {items && features.businessWrites && access.manage && access.jobs.includes('validate') && (
        <CatalogActions access={access} refresh={query.refetch} />
      )}
      {query.isError || (query.isSuccess && !data) ? (
        <Alert
          type="error"
          message="读取失败或数据范围已变化，请重新查询"
          action={
            <Button onClick={() => (stack.length ? apply(filter) : query.refetch())}>重试</Button>
          }
        />
      ) : !data ? (
        <Spin />
      ) : (
        <>
          {dashboard && data.items.length > 0 && (
            <Card title={filter.date + ' · ' + (filter.scene || '全部场景')} size="small">
              <dl className="pilot-facts">
                {fields.dashboard.slice(1).map((k) => (
                  <div key={k}>
                    <dt>{label(k)}</dt>
                    <dd>
                      <Typography.Title level={4}>{value(data.items[0], k)}</Typography.Title>
                      <div className="business-diff">
                        环比 {compare(data.items[0], data.items[1], k)} · 同比{' '}
                        {compare(data.items[0], data.items[7], k)}
                      </div>
                    </dd>
                  </div>
                ))}
                <div>
                  <dt>广告收入</dt>
                  <dd>账本未接入</dd>
                  {features.dailyReports && (
                    <dd>
                      正式收入不可用。隔离日账按账户核对，不区分场景。
                      <AccountDrill day={filter.date} />
                    </dd>
                  )}
                </div>
              </dl>
              <Typography.Text className="business-note">
                环比对照前一日，同比对照上年同日。点击率按有效曝光去重，转化率按可归因点击去重。
              </Typography.Text>
            </Card>
          )}
          <Card
            size="small"
            title={
              dashboard ? '近七日与上年同日' : titles[kind] + ' · 第 ' + (stack.length + 1) + ' 页'
            }
          >
            <div className="pilot-stack">
              <Typography.Text className="business-note">
                {data.coverage} · {data.asOf ? '截止 ' + data.asOf : '无统一截止时间'} {data.batch}
              </Typography.Text>
              {!data.items.length ? (
                <Empty description="该范围内暂无可查看记录" />
              ) : (
                <>
                  <div className="business-wide">
                    <Table<Row>
                      size="middle"
                      pagination={false}
                      rowKey="id"
                      dataSource={data.items}
                      columns={columns}
                      scroll={{ x: 'max-content' }}
                    />
                  </div>
                  <div className="business-small">
                    {data.items.map((r) => (
                      <article key={r.id} data-row-key={r.id}>
                        <dl className="pilot-facts">
                          {fields[kind].map((k) => (
                            <div key={k}>
                              <dt>{label(k)}</dt>
                              <dd>{link(r, k)}</dd>
                            </div>
                          ))}
                        </dl>
                      </article>
                    ))}
                  </div>
                </>
              )}
              {!dashboard && (
                <Space>
                  <Button
                    disabled={!stack.length}
                    onClick={() => setState({ filter, stack: stack.slice(0, -1) })}
                  >
                    上一页
                  </Button>
                  <Button
                    disabled={!data.nextCursor}
                    onClick={() => setState({ filter, stack: [...stack, data.nextCursor!] })}
                  >
                    下一页
                  </Button>
                </Space>
              )}
            </div>
          </Card>
        </>
      )}
    </div>
  );
}
function Detail({ id, access }: { id: string; access: Access }) {
  const query = useRead<{ item: Row; related: Row[] }>('catalog/items/' + encodeURIComponent(id));
  const { root, source, origin } = useCatalogOrigin(query.isSuccess);
  const batch = new URLSearchParams(useLocation().search).get('batch');
  const row = query.data?.item;
  if (query.isError || (row && row.id !== id))
    return <Alert type="error" message="物料不可用" action={<Link to="/items">物料管理</Link>} />;
  if (!row) return <Spin />;
  return (
    <div ref={root} className="pilot-stack">
      <PageHeader
        title={row.title}
        description={'物料 ' + id + ' · 权威版本 ' + row.version}
        extra={source ? <Back source={source} /> : <Link to="/items">物料管理</Link>}
      />
      <Card size="small">
        <Descriptions
          column={{ xs: 1, sm: 2, lg: 3 }}
          items={['status', 'index', 'category', 'tags', 'vector', 'model', 'description'].map(
            (k) => ({ label: names[k], children: value(row, k) }),
          )}
        />
      </Card>
      {features.businessWrites && access.manage && (
        <CatalogActions access={access} row={row} refresh={query.refetch} />
      )}
      <Card size="small" title="同分类物料">
        <Space wrap>
          {query.data?.related.map((r) => (
            <Link key={r.id} {...origin(r.id)} to={'/items/' + r.id}>
              {r.title}
            </Link>
          ))}
          {!query.data?.related.length && '暂无相似项'}
        </Space>
      </Card>
      {access.areas.includes('events') && <Evidence itemId={id} batch={batch ?? ''} />}
    </div>
  );
}
export function Evidence({
  itemId,
  userId,
  batch,
}: {
  itemId?: string;
  userId?: string;
  batch: string;
}) {
  const sourceParams = new URLSearchParams(useLocation().search);
  const context = Object.fromEntries(
    [...sourceParams].filter(([k]) => k === 'date' || k === 'scene'),
  );
  const linkedItem = sourceParams.get('itemId');
  const filter = {
    ...context,
    ...(itemId ? { itemId } : { userId, ...(linkedItem ? { itemId: linkedItem } : {}) }),
    ...(batch ? { batch } : {}),
  };
  const q = useRead<Page>('events/search', {}, { filter, limit: 10 });
  const { root, origin, source } = useCatalogOrigin(q.isSuccess);
  return (
    <div ref={root} className="business-timeline">
      <Card size="small" title="行为时间轴" extra={userId ? <Back source={source} /> : null}>
        {q.isError ? (
          '行为来源不可用'
        ) : !q.data ? (
          <Spin />
        ) : (
          <div className="pilot-stack">
            <span>
              截止 {q.data.asOf} · {q.data.batch} {context.date} {context.scene}{' '}
              {userId && linkedItem ? ' · 来源物料 ' + linkedItem : ''}
            </span>
            {itemId && (
              <span>
                最近 {q.data.items.length} 条中，有效曝光{' '}
                {q.data.items.filter((r) => r.type === '曝光' && r.status === '有效').length}{' '}
                次，点击{' '}
                {q.data.items.filter((r) => r.type === '点击' && r.status === '有效').length} 次
              </span>
            )}
            {q.data.items.map((r) => (
              <Space wrap key={r.id} data-row-key={r.id}>
                <Tag>{r.type}</Tag>
                {r.status}
                <span>{r.time}</span>
                {userId && r.itemId && (
                  <Link
                    {...origin(r.id)}
                    to={
                      '/items/' +
                      r.itemId +
                      '?' +
                      new URLSearchParams({ ...context, batch: q.data.batch })
                    }
                  >
                    物料 {r.itemId}
                  </Link>
                )}
                <span>召回 {r.recall || '未知'}</span>
              </Space>
            ))}
            {!q.data.items.length && '暂无记录'}
            {itemId && (
              <Link
                {...origin(itemId)}
                to={'/events?' + new URLSearchParams({ ...context, itemId, batch: q.data.batch })}
              >
                查看全部事件
              </Link>
            )}
          </div>
        )}
      </Card>
    </div>
  );
}
