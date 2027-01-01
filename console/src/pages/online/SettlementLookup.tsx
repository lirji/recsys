import { useState } from 'react';
import { Alert, Button, Input, Select } from 'antd';
import { useQuery } from '@tanstack/react-query';
import { Link } from 'react-router-dom';
import { actionSettlement, conversionEvent, UUID_PATTERN } from '../../api/sandboxActions';
import ScopedPanel from '../../components/ScopedPanel';
import { assertIdentity } from '../../api/scoped';
import type { ExposureIdentity } from '../../api/exposure';

export default function SettlementLookup() {
  return (
    <ScopedPanel>{(identity) => <Lookup key={identity.epoch} identity={identity} />}</ScopedPanel>
  );
}

// 只按既有资格或独立事件回查，不创建交付、不绑定上报队列。
function Lookup({ identity }: { identity: ExposureIdentity }) {
  const [kind, setKind] = useState('click');
  const [number, setNumber] = useState('');
  const [owner, setOwner] = useState('');
  const [intent, setIntent] = useState(0);
  const q = useQuery({
    queryKey: ['receipt-lookup', identity.scope, identity.epoch, kind, number, owner, intent],
    enabled: intent > 0,
    retry: false,
    gcTime: 0,
    refetchOnWindowFocus: false,
    refetchOnReconnect: false,
    queryFn: async ({ signal }) => {
      const x =
        kind === 'event'
          ? await conversionEvent('get', owner, number, null, identity, signal)
          : await actionSettlement(
              number,
              identity,
              signal,
              kind === 'click' ? 'click' : 'conversion',
            );
      await assertIdentity(identity, signal);
      if ('settlement' in x)
        return {
          ...x.settlement,
          owner: x.advertiserId,
          receipt: x.outcomeId,
          visible: null,
          status: x.status,
        };
      return {
        ...x,
        owner: null,
        receipt: x.clickReceiptId ?? x.outcomeId,
        visible: x.visibleReceiptId,
        status: x.progress,
      };
    },
  });
  const result = intent && q.isSuccess && !q.isFetching ? q.data : null;
  return (
    <details>
      <summary>按原号回查沙箱凭证</summary>
      <form
        className="ad-controls"
        onSubmit={(e) => {
          e.preventDefault();
          setIntent((n) => n + 1);
        }}
      >
        <label>
          核对依据
          <Select
            aria-label="核对依据"
            value={kind}
            onChange={(v) => {
              setIntent(0);
              setKind(v);
              setNumber('');
              setOwner('');
            }}
            options={[
              { label: '点击资格', value: 'click' },
              { label: '转化资格', value: 'conversion' },
              { label: '独立转化事件', value: 'event' },
            ]}
          />
        </label>
        {kind === 'event' && (
          <label>
            转化账户
            <Input
              required
              pattern="[1-9][0-9]{0,18}"
              value={owner}
              onChange={(e) => {
                setIntent(0);
                setOwner(e.target.value);
              }}
            />
          </label>
        )}
        <label>
          {kind === 'event' ? '事件号' : '资格号'}（UUID）
          <Input
            value={number}
            onChange={(e) => {
              setIntent(0);
              setNumber(e.target.value.trim());
            }}
          />
        </label>
        <Button htmlType="submit" disabled={!UUID_PATTERN.test(number)} loading={q.isFetching}>
          查询原号
        </Button>
      </form>
      {!!intent && q.isError && (
        <Alert type="warning" message="未核验到可读取的凭证。请检查原号与授权，未发起回传。" />
      )}
      {result && (
        <div className="ad-work" aria-live="polite">
          <strong>
            沙箱 · 预算日 {result.budgetDate} · {result.status}
          </strong>
          <div>
            报价 ¥{result.quotedAmount} · 实收{' '}
            {result.chargedAmount === null ? '未确认' : '¥' + result.chargedAmount}
          </div>
          {result.visible && <div>可见回执 {result.visible}</div>}
          {result.receipt && <div>业务回执 {result.receipt}</div>}
          {result.ledgerId && <div>账本编号 {result.ledgerId}</div>}
          {result.owner && (
            <Link to={'/advertiser/' + result.owner + '/report?budgetDate=' + result.budgetDate}>
              核对同户预算日
            </Link>
          )}
        </div>
      )}
    </details>
  );
}
