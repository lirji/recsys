import { Button, Popconfirm, Space, Typography } from 'antd';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import type { SponsoredAd } from '../../api/types';
import { postAdClick, postAdConversion, postAdOutcome } from '../../api/ads';
import { toApiError } from '../../api/errors';
import { exposureEpoch } from '../../exposure/identity';

type Action = '点击' | '转化' | 'outcome';
type Receipt = { action: Action; text: string; eventId?: string; pending?: boolean };
export default function AdActions({
  ad,
  userId,
  requestId,
  disabled,
}: {
  ad: SponsoredAd;
  userId: number;
  requestId: string;
  disabled: boolean;
}) {
  const client = useQueryClient();
  const queryKey = ['ad-receipts', requestId, userId, ad.adId];
  const receipts = useQuery<Receipt[]>({ queryKey, enabled: false }).data ?? [];
  const invalid =
    !ad.adId ||
    !ad.advertiserId ||
    !Number.isSafeInteger(userId) ||
    userId <= 0 ||
    !requestId.trim();
  const send = async (action: Action) => {
    // 按原交付记录互斥；切页返回仍可核对，不将超时转换为新的事件。
    const prior = client.getQueryData<Receipt[]>(queryKey) ?? [];
    if (disabled || invalid || prior.some((r) => r.pending || r.action === action)) return;
    const eventId =
      action === 'outcome' ? `${requestId}:${ad.adId}:outcome:${Date.now()}` : undefined;
    const epoch = exposureEpoch();
    const save = (text: string, pending = false) => {
      if (epoch === exposureEpoch())
        client.setQueryData(queryKey, [...prior, { action, text, pending, eventId }]);
    };
    save('提交中', true);
    try {
      if (eventId) {
        const ok = await postAdOutcome({
          eventId,
          advertiserId: ad.advertiserId,
          userId,
          objective: 'purchase',
          value: 1,
        });
        save(ok === true ? '已新增' : ok === false ? '重复事件，未新增' : '结果未知，请核对');
      } else {
        await (action === '点击' ? postAdClick : postAdConversion)({
          requestId,
          userId,
          adId: ad.adId,
        });
        save('接口已接收，请核对账本');
      }
    } catch (error) {
      const info = toApiError(error);
      save(
        info.status && [400, 401, 403, 404, 422].includes(info.status)
          ? info.message
          : `结果未知，请先核对 · ${info.code}`,
      );
    }
  };
  if (invalid) return <span>缺少精确标识，已停用回传</span>;
  return (
    <Space direction="vertical">
      <Space wrap>
        {(['点击', '转化', 'outcome'] as const).map((action) => {
          const blocked = disabled || receipts.some((r) => r.pending || r.action === action);
          return (
            <Popconfirm
              key={action}
              disabled={blocked}
              title={`确认回传${action}？`}
              description={`用户 ${userId} · 广告 ${ad.adId} · 请求 ${requestId}。将写入业务事件，可能影响归因或计费。`}
              okText="确认回传"
              onConfirm={() => send(action)}
            >
              <Button size="small" disabled={blocked}>
                {action}
              </Button>
            </Popconfirm>
          );
        })}
      </Space>
      <div role="status">
        {receipts.map((r) => (
          <div key={r.action}>
            {r.action} · {r.text}
            {r.eventId && (
              <Typography.Paragraph className="mono" copyable>
                {r.eventId}
              </Typography.Paragraph>
            )}
          </div>
        ))}
      </div>
    </Space>
  );
}
