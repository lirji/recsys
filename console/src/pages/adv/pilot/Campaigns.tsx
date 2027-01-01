import { Link, useNavigate, useParams, useSearchParams } from 'react-router-dom';
import { Alert, Button, Select } from 'antd';
import { advertiserId } from '../../../api/advertiserIds';
import { amount, count, id, page, time, validAmount } from '../../../api/pilot';
import {
  array,
  bool,
  identifier,
  integer,
  object,
  oneOf,
  requireData,
  text,
} from '../../../api/contract';
import CursorButtons from '../../../components/CursorButtons';
import { useCatalogOrigin } from '../../../components/adv/useCatalogOrigin';
import { Facts, Loading, Records, Status, Ticket } from './common';
import { label, useData, usePager, type Props, type Field } from './state';

const states = ['ACTIVE', 'DRAFT', 'PAUSED', 'ARCHIVED'] as const;
type Kind = 'CAMPAIGN' | 'GROUP' | 'AD';
const names = { CAMPAIGN: '计划', GROUP: '广告组', AD: '广告' };
function parse(v: unknown, kind: Kind, parent?: string, ref?: string) {
  const p = object(v),
    version = count(p.version),
    phase = oneOf(p.phase, ['EFFECTIVE', 'PENDING']);
  const result = page(p, (r) => {
    const x = object(r.item),
      key = id(kind === 'AD' ? x.adId : x.id);
    if (parent) requireData(id(kind === 'AD' ? x.groupId : x.campaignId) === parent);
    if (ref) requireData(key === ref);
    const revision = id(x.revision),
      actions = array(r.allowedActions, 6).map((a) =>
        oneOf(a, ['EDIT', 'PAUSE', 'ACTIVATE', 'ARCHIVE', 'BIND']),
      );
    const holds = array(r.restrictions, 20).map((h) => label(identifier(h)));
    const effective = bool(r.effective);
    requireData(effective === !holds.length);
    const name = kind === 'AD' ? '广告' : text(x.name, 80);
    const state = kind === 'AD' ? null : oneOf(x.state, states);
    const daily = kind === 'GROUP' && x.daily == null ? '' : kind === 'AD' ? '' : amount(x.daily);
    const rows =
      kind === 'AD'
        ? { 广告版本: id(x.adVersion), 物料: id(x.itemId) }
        : kind === 'GROUP'
          ? {
              计费: identifier(x.bidType),
              受众: x.audienceId == null ? '不限' : id(x.audienceId),
              时段: integer(x.startHour) + ' 至 ' + integer(x.endHour) + ' 时',
              日预算: daily || '继承计划',
            }
          : {
              目标: label(identifier(x.objective)),
              开始: time(x.startMs),
              结束: time(x.endMs),
              日预算: daily,
            };
    return { key, name, revision, state, actions, holds, effective, rows, x, daily };
  });
  if (ref) requireData(result.items.length === 1);
  return { ...result, version, phase };
}
type Item = ReturnType<typeof parse>['items'][number];
const positive = (v: string) => {
  try {
    return advertiserId(v) === v;
  } catch {
    return false;
  }
};
const instant = (s: string) => {
  requireData(/^\d{4}-\d\d-\d\d \d\d:\d\d:\d\d$/.test(s));
  const ms = String(Date.parse(s.replace(' ', 'T') + '+08:00'));
  requireData(time(ms) === s);
  return ms;
};
function changes(kind: Kind, row?: Item): Field[] {
  const x = row?.x;
  const fields: Field[] = [
    {
      name: 'name',
      title: '名称',
      value: row?.name,
      check: (v) => v.trim() === v && v.length <= 80,
    },
    {
      name: 'daily',
      title: kind === 'GROUP' ? '日预算（元，留空继承）' : '日预算（元）',
      value: row?.daily,
      optional: kind === 'GROUP',
      check: (v) => validAmount(v),
    },
  ];
  return kind === 'CAMPAIGN'
    ? fields.concat([
        {
          name: 'objective',
          title: '目标',
          value: x && identifier(x.objective),
          choices: ['TRAFFIC', 'AWARENESS', 'PURCHASE'],
        },
        ...['startMs', 'endMs'].map((name, i) => ({
          name,
          title: (i ? '结束' : '开始') + '（上海时间 YYYY-MM-DD HH:mm:ss）',
          value: x && time(x[name]),
        })),
      ])
    : fields.concat([
        {
          name: 'bidType',
          title: '计费方式',
          value: x && identifier(x.bidType),
          choices: ['CPC', 'CPM', 'CPA'],
        },
        {
          name: 'audienceId',
          title: '受众编号（留空不限）',
          optional: true,
          value: x?.audienceId ? id(x.audienceId) : '',
          check: positive,
        },
        ...['startHour', 'endHour'].map((name, i) => ({
          name,
          title: (i ? '结束' : '开始') + '小时（上海时间）',
          value: x && String(x[name]),
          check: (v: string) => /^(\d|1\d|2[0-4])$/.test(v),
        })),
      ]);
}
export default function Campaigns({ s, open }: Props) {
  const { campaignId: p, groupId: g } = useParams();
  const [params, change] = useSearchParams();
  const filter = states.find((v) => v === params.get('state')) ?? '';
  const kind: Kind = g ? 'AD' : p ? 'GROUP' : 'CAMPAIGN';
  const root = '/advertiser/' + s.owner + '/campaigns';
  const path = g ? 'groups/' + g + '/ads' : p ? 'campaigns/' + p + '/groups' : 'campaigns';
  const { cursor, buttons } = usePager(s, path + filter);
  const plan = useData(
    s,
    'campaigns/' + p,
    (v) => parse(v, 'CAMPAIGN', undefined, p),
    undefined,
    !!p,
  );
  const group = useData(
    s,
    'campaigns/' + p + '/groups/' + g,
    (v) => parse(v, 'GROUP', p, g),
    undefined,
    !!g && !!plan.data && !plan.isError,
  );
  const valid =
    !p ||
    (!!plan.data &&
      !plan.isError &&
      (!g || (!!group.data && !group.isError && group.data.version === plan.data.version)));
  const list = useData(
    s,
    path,
    (v) => parse(v, kind, g ?? p),
    { cursor, limit: 10, state: filter || undefined },
    valid,
  );
  const data = list.data,
    nav = useCatalogOrigin(!!data && !list.isFetching);
  const navigate = useNavigate();
  const parent = plan.data?.items[0],
    child = group.data?.items[0];
  const back = g ? root + '/' + p : p ? root : '/advertiser/' + s.owner;
  function edit(k: Kind, action: string, row?: Item) {
    const ancestor = k === 'AD' ? child : k === 'GROUP' ? parent : undefined;
    const fields: Field[] = row
      ? []
      : [{ name: 'resourceRef', title: names[k] + '编号', check: positive }];
    if (action === 'CREATE' || action === 'EDIT') fields.push(...changes(k, row));
    if (k === 'AD')
      fields.push({ name: 'expectedAdVersion', title: '已核对的广告版本', check: positive });
    open({
      title: label(action) + (k === 'AD' ? '' : names[k]),
      summary: {
        对象: row ? row.name + ' #' + row.key : '新' + names[k],
        修订: row?.revision ?? '0',
        父级: ancestor
          ? ancestor.name + ' #' + ancestor.key + ' · 修订 ' + ancestor.revision
          : '广告主',
        影响: action === 'ARCHIVE' ? '归档后不可恢复' : '提交目录，传播完成后按限制判定生效',
      },
      fields,
      body: (values) => {
        const { resourceRef, expectedAdVersion, ...v } = values;
        let delta = null;
        if (action === 'CREATE' || action === 'EDIT') {
          if (k === 'CAMPAIGN') {
            const startMs = instant(v.startMs),
              endMs = instant(v.endMs);
            requireData(+startMs < +endMs);
            delta = { ...v, startMs, endMs, timeZone: 'Asia/Shanghai' };
          } else {
            requireData(+v.startHour < +v.endHour);
            delta = {
              ...v,
              startHour: +v.startHour,
              endHour: +v.endHour,
              daily: v.daily || null,
              audienceId: v.audienceId || null,
            };
          }
        }
        return {
          kind: k,
          action,
          resourceRef: row?.key ?? resourceRef,
          parentRef: ancestor?.key ?? null,
          expectedVersion: row?.revision ?? '0',
          expectedParentVersion: ancestor?.revision ?? null,
          expectedAdVersion: expectedAdVersion ?? null,
          changes: delta,
        };
      },
    });
  }
  const issue =
    p && (!parent || plan.isError || plan.isFetching)
      ? plan
      : g && (!child || group.isError || group.isFetching)
        ? group
        : null;
  if (issue) return <Loading q={issue} />;
  const reload = () => {
    if (p) void plan.refetch();
    if (g) void group.refetch();
    void list.refetch();
  };
  if (
    !valid ||
    (data &&
      [plan.data, group.data].some(
        (x) => x && (x.version !== data.version || x.phase !== data.phase),
      ))
  )
    return (
      <Alert
        type="warning"
        message="目录版本不一致，已停止操作"
        action={<Button onClick={reload}>重新核对</Button>}
      />
    );
  if (!data || list.isError || list.isFetching) return <Loading q={list} />;
  const writable = s.permissions.edit && data.phase === 'EFFECTIVE';
  const item = (r: Item, k: Kind, link?: string) => (
    <div key={k + r.key} data-row-key={r.key}>
      <Ticket
        title={
          link ? (
            <Link {...nav.origin(r.key)} to={link}>
              {r.name} #{r.key}
            </Link>
          ) : (
            r.name + ' #' + r.key
          )
        }
        status={
          <>
            {r.state && <Status code={r.state} />}修订 {r.revision} ·{' '}
            {r.effective ? '符合当前目录条件' : r.holds.join('、')}
          </>
        }
      >
        <Facts
          rows={
            k === 'GROUP' && !r.daily && parent
              ? { ...r.rows, 日预算: '继承计划 · ' + parent.daily + ' CNY' }
              : r.rows
          }
        />
        {writable && r.actions.length > 0 && (
          <div className="catalog-links">
            {r.actions.map((a) => (
              <Button key={a} onClick={() => edit(k, a, r)}>
                {a === 'BIND' ? '更新绑定版本' : label(a)}
              </Button>
            ))}
          </div>
        )}
      </Ticket>
    </div>
  );
  return (
    <div className="pilot-stack" ref={nav.root}>
      <div className="catalog-links">
        <Button onClick={() => (nav.source ? navigate(-1) : navigate(back))}>返回上级</Button>
        目录版本 {data.version}
        <Status code={data.phase} />
        <Button onClick={reload}>重新核对</Button>
      </div>
      {parent && item(parent, 'CAMPAIGN')}
      {child && item(child, 'GROUP')}
      <div className="catalog-links">
        <strong>{names[kind]}列表</strong>
        {!g && (
          <Select
            aria-label="状态筛选"
            value={filter}
            options={['', ...states].map((value) => ({ value, label: label(value) || '全部状态' }))}
            onChange={(state) => change(state ? { state } : {}, { replace: true })}
          />
        )}
        {writable && parent?.state !== 'ARCHIVED' && child?.state !== 'ARCHIVED' && (
          <Button type="primary" onClick={() => edit(kind, g ? 'BIND' : 'CREATE')}>
            {g ? '绑定新广告' : '新建' + names[kind]}
          </Button>
        )}
      </div>
      <Records>
        {data.items.map((r) =>
          item(
            r,
            kind,
            g
              ? '/advertiser/ad/' + r.key
              : p
                ? root + '/' + p + '/groups/' + r.key
                : root + '/' + r.key,
          ),
        )}
      </Records>
      <CursorButtons label={names[kind]} {...buttons} next={data.next} />
    </div>
  );
}
