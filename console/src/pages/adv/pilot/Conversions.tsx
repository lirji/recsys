import { label } from './state';
import { useState } from 'react';
import { Button, Input, Select } from 'antd';
import { page, time, uid, type Row, type Scope } from '../../../api/pilot';
import { identifier, object, requireData, validCommandId } from '../../../api/contract';
import CursorButtons from '../../../components/CursorButtons';
import { Facts, Loading, Records, Status, Ticket } from './common';
import { useData, usePager } from './state';

function event(r: Row) {
  const key = uid(r.id),
    source = identifier(r.sourceLabel);
  requireData(/^[a-f0-9]{12}$/.test(source) && r.acceptance === 'ACCEPTED');
  return {
    key,
    source,
    rows: {
      接收: <Status code="ACCEPTED" />,
      归因: (
        <Status code={r.attribution === 'PENDING' ? 'WAITING_TOUCH' : identifier(r.attribution)} />
      ),
      结算: <Status code={identifier(r.settlement)} />,
      目标: label(identifier(r.objective)),
      发生时间: time(r.occurredAt),
      接收时间: time(r.acceptedAt),
      下次核对: r.nextCheckAt == null ? '未安排' : time(r.nextCheckAt),
      原因: r.reason == null ? '无' : label(identifier(r.reason)),
      调整: r.adjustment == null ? '无' : label(identifier(r.adjustment)),
    },
  };
}
export default function Conversions({ s }: { s: Scope }) {
  const [days, setDays] = useState(7),
    [end, setEnd] = useState(Date.now);
  const [key, setKey] = useState(''),
    [detail, show] = useState('');
  const { cursor, buttons } = usePager(s, 'events' + days + end);
  const q = useData(
    s,
    'conversion-events',
    (v) => page(v, event),
    { cursor, limit: 10, startMs: end - days * 86400000, endMs: end },
    !detail,
  );
  const single = useData(
    s,
    'conversion-events/' + detail,
    (v) => {
      const row = event(object(v));
      requireData(row.key === detail);
      return row;
    },
    undefined,
    !!detail,
  );
  const current = detail ? single : q;
  const rows = detail ? (single.data ? [single.data] : []) : (q.data?.items ?? []);
  return (
    <>
      <div className="catalog-links">
        {detail ? (
          <Button onClick={() => show('')}>返回事件列表</Button>
        ) : (
          <>
            <Select
              aria-label="接收时间范围"
              value={days}
              options={[1, 7, 31].map((value) => ({ value, label: '近 ' + value + ' 天' }))}
              onChange={(v) => {
                setDays(v);
                setEnd(Date.now());
              }}
            />
            <Button onClick={() => setEnd(Date.now())}>刷新事件</Button>
          </>
        )}
        <Input
          className="pilot-key"
          value={key}
          aria-label="管理事件号"
          placeholder="管理事件号"
          onChange={(e) => setKey(e.target.value)}
        />
        <Button
          disabled={!validCommandId(key)}
          onClick={() => (detail === key ? void single.refetch() : show(key))}
        >
          按事件号查询
        </Button>
      </div>
      {current.isFetching || current.isError || !current.data ? (
        <Loading q={current} />
      ) : (
        <>
          <Records>
            {rows.map((r) => (
              <Ticket key={r.key} title={'来源 ' + r.source} status={r.key}>
                <Facts rows={r.rows} />
                {!detail && (
                  <Button
                    onClick={() => {
                      show(r.key);
                      setKey(r.key);
                    }}
                  >
                    核对事件
                  </Button>
                )}
              </Ticket>
            ))}
          </Records>
          {!detail && <CursorButtons label="转化" {...buttons} next={q.data?.next} />}
        </>
      )}
    </>
  );
}
