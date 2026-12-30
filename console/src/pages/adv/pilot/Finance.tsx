import { useState } from 'react';
import { Alert, Button, Radio } from 'antd';
import { amount, count, financeReceipt, id, page, validAmount } from '../../../api/pilot';
import { bool, identifier, object, oneOf, requireData, text } from '../../../api/contract';
import CursorButtons from '../../../components/CursorButtons';
import { Facts, Loading, Records, Status, Ticket } from './common';
import { label, useData, usePager, type Props, type Field } from './state';

const reason: Field = {
  name: 'reasonCode',
  title: '原因代码',
  check: (v) => /^[A-Z][A-Z0-9_]{1,47}$/.test(v),
  hint: '2～48 位大写字母、数字或下划线，以字母开头',
};
const tabs = { commands: '申请与复核', entries: '记账凭证', statements: '日结对账' };
type Tab = keyof typeof tabs;
function balance(raw: unknown, owner: string) {
  const r = object(raw);
  requireData(id(r.accountId) === owner && r.currency === 'CNY' && r.traffic === 'ISOLATED');
  return {
    version: count(r.version),
    creating: bool(r.creating),
    dispatching: bool(r.dispatching),
    closed: r.closedThrough == null ? '尚未结账' : text(r.closedThrough),
    stats: {
      可用: amount(r.available),
      广告冻结: amount(r.held),
      退款中: amount(r.refunding),
      在途充值与冲正: amount(r.incoming),
      已入账: amount(r.posted),
    },
  };
}
function records(v: unknown, tab: Tab) {
  return page(v, (r) => {
    if (tab === 'commands') {
      const c = financeReceipt(r);
      return {
        key: c.id,
        title: label(c.action) + ' · ' + c.amount + ' 元',
        state: c.state,
        c,
        rows: {
          命令号: c.id,
          申请时间: c.submitted,
          更新时间: c.updated,
          原凭证: c.original ?? '无',
          原因: c.reason,
          申请版本: c.version,
          发起人: c.mine ? '本人' : '其他主体',
          原申请: c.target ?? '无',
        },
      };
    }
    if (tab === 'entries')
      return {
        key: identifier(r.entryId),
        title: label(identifier(r.kind)) + ' · ' + amount(r.amount) + ' 元',
        rows: {
          凭证号: identifier(r.entryId),
          原凭证: r.originalRef == null ? '无' : identifier(r.originalRef),
          日期: text(r.day),
          借方: identifier(r.debit),
          贷方: identifier(r.credit),
          版本: count(r.version),
        },
      };
    return {
      key: text(r.day),
      title: text(r.day),
      state: oneOf(r.state, ['OPEN', 'CLOSED']),
      rows: {
        期初: amount(r.opening),
        流入: amount(r.inflow),
        流出: amount(r.outflow),
        期末: amount(r.closing),
        差额: amount(r.difference, true),
        未匹配: count(r.unmatched),
      },
    };
  });
}
export default function Finance({ s, open }: Props) {
  const [tab, set] = useState<Tab>('commands');
  const { cursor, buttons } = usePager(s, tab);
  const account = useData(s, 'finance/accounts/' + s.owner, (v) => balance(v, s.owner));
  const list = useData(
    s,
    'finance/' + tab,
    (v) => records(v, tab),
    { cursor, limit: 10 },
    !!account.data && !account.isError,
  );
  const a = account.data;
  if (!a || account.isError || account.isFetching) return <Loading q={account} />;
  const common = { accountId: s.owner, currency: 'CNY', expectedVersion: a.version };
  const refresh = () => {
    void account.refetch();
    void list.refetch();
  };
  function apply(action: string) {
    open({
      title: '申请' + label(action),
      summary: {
        账户版本: common.expectedVersion,
        影响: action === 'REFUND' ? '占用可用余额，复核后进入退款流程' : '复核前不增加可用余额',
      },
      fields: [
        {
          name: 'amount',
          title: '金额（元）',
          check: (v) => validAmount(v),
          hint: '正数，最多六位小数，不超过 90 亿元',
        },
        ...(action === 'TOP_UP'
          ? []
          : [
              {
                name: 'originalRef',
                title: action === 'REFUND' ? '原充值凭证号' : '原广告扣费凭证号（仅全额冲正）',
              },
            ]),
        reason,
      ],
      body: (v) => ({
        ...common,
        action,
        amount: v.amount,
        originalRef: v.originalRef || null,
        reasonCode: v.reasonCode,
      }),
    });
  }
  function review(c: ReturnType<typeof financeReceipt>, action: string) {
    open({
      title: label(action) + label(c.action) + '申请',
      summary: {
        申请号: c.id,
        原凭证: c.original ?? '无',
        金额: c.amount + ' 元',
        版本: common.expectedVersion,
        条件摘要: c.sha,
        操作主体: '当前复核人',
        影响:
          action === 'REJECT'
            ? '拒绝并释放本次申请占用'
            : c.action === 'REVERSE'
              ? '通过后立即记入反向凭证'
              : '通过后进入渠道待办，需另查入账状态',
      },
      fields: [reason],
      body: (v) => ({
        ...common,
        action,
        amount: c.amount,
        originalRef: c.original,
        targetCommandId: c.id,
        conditionSha: c.sha,
        reasonCode: v.reasonCode,
      }),
    });
  }
  return (
    <>
      <Ticket title={'账户 #' + s.owner + ' · CNY'} status={'版本 ' + a.version}>
        <Facts
          rows={{
            ...a.stats,
            已结至: a.closed,
            余额核对时间: new Date(account.dataUpdatedAt).toLocaleString('zh-CN', {
              timeZone: 'Asia/Shanghai',
            }),
          }}
        />
        {!a.dispatching && <Alert type="warning" message="已暂停渠道下发，已有回执仍可核对" />}
        <div className="catalog-links">
          <Button onClick={refresh}>刷新账务</Button>
          {s.permissions.make &&
            a.creating &&
            ['TOP_UP', 'REFUND', 'REVERSE'].map((x) => (
              <Button
                key={x}
                type={x === 'TOP_UP' ? 'primary' : 'default'}
                onClick={() => apply(x)}
              >
                申请{label(x)}
              </Button>
            ))}
        </div>
      </Ticket>
      <Radio.Group
        aria-label="账务记录"
        value={tab}
        onChange={(e) => set(e.target.value)}
        options={Object.entries(tabs).map(([value, label]) => ({ value, label }))}
      />
      {!list.data || list.isError || list.isFetching ? (
        <Loading q={list} />
      ) : (
        <>
          <Records>
            {list.data.items.map((r) => {
              const c = r.c;
              return (
                <Ticket key={r.key} title={r.title} status={r.state && <Status code={r.state} />}>
                  <Facts rows={r.rows} />
                  {c &&
                    c.state === 'REVIEW' &&
                    s.permissions.review &&
                    (c.mine ? (
                      <span>本人申请须由其他人复核</span>
                    ) : (
                      <div className="catalog-links">
                        {a.creating && BigInt(c.version) + 1n === BigInt(a.version) ? (
                          <Button type="primary" onClick={() => review(c, 'APPROVE')}>
                            通过
                          </Button>
                        ) : (
                          <span>已停收或版本变化，不能通过</span>
                        )}
                        <Button onClick={() => review(c, 'REJECT')}>拒绝</Button>
                      </div>
                    ))}
                </Ticket>
              );
            })}
          </Records>
          <CursorButtons label={tabs[tab]} {...buttons} next={list.data.next} />
        </>
      )}
    </>
  );
}
