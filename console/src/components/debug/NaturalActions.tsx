import { useUserActions } from '../../hooks/useUserActions';
import { Button, Popconfirm, Space } from 'antd';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { Link } from 'react-router-dom';
import { makeEvent, reportBehavior } from '../../api/behavior';
import { toApiError } from '../../api/errors';
import { queryKeys } from '../../api/queryKeys';
import type { RecommendItem } from '../../api/types';
import { exposureEpoch } from '../../exposure/identity';

type Action = 'IMPRESSION' | 'CLICK';
type Receipt = { action: Action; text: string; pending?: boolean };

export default function NaturalActions({
  item,
  batch,
  userId,
  scene,
  disabled,
  allowImpression,
}: {
  item: RecommendItem;
  batch: string;
  userId: number;
  scene: string;
  disabled: boolean;
  allowImpression: boolean;
}) {
  const client = useQueryClient();
  const { itemId, exposureId } = item;
  const queryKey = ['natural-receipt', batch, userId, scene, itemId, exposureId];
  const receipts = useQuery<Receipt[]>({ queryKey, enabled: false }).data ?? [];
  const valid =
    Number.isSafeInteger(itemId) &&
    itemId > 0 &&
    Number.isSafeInteger(userId) &&
    userId > 0 &&
    !!scene.trim() &&
    typeof exposureId === 'string' &&
    exposureId.length <= 128 &&
    !!exposureId.trim() &&
    exposureId.trim() === exposureId;
  const actions = useUserActions(userId, valid);
  if (!valid) return <span className="action-note">标识无效，无法回传</span>;

  if (!actions?.report) return <span className="action-note">未获回传授权</span>;
  const blocked = (action: Action, saved = receipts) =>
    disabled || saved.some((r) => r.pending || r.action === action);
  const send = async (action: Action) => {
    // 缓存先占位，覆盖同一事件循环的双击。只在同次交付内阻止重复意图。
    const prior = client.getQueryData<Receipt[]>(queryKey) ?? [];
    if (blocked(action, prior)) return;
    const epoch = exposureEpoch();
    const set = (text: string, pending = false) => {
      if (epoch === exposureEpoch())
        client.setQueryData(queryKey, [...prior, { action, text, pending }]);
    };
    set('提交中', true);
    try {
      const ok = await reportBehavior(makeEvent(userId, itemId, action, scene, 1, exposureId));
      set(ok ? '接口已接收' : '回执未确认');
    } catch (error) {
      const info = toApiError(error);
      set(
        info.status && [400, 401, 403, 404, 422].includes(info.status)
          ? info.message
          : '结果未知，请核对',
      );
    }
    if (epoch === exposureEpoch())
      void client.invalidateQueries({ queryKey: queryKeys.user360(userId) });
  };

  return (
    <div className="action-note">
      <Space wrap>
        {allowImpression && (
          <Popconfirm
            title="额外记录一次曝光？"
            description={`用户 ${userId} · 物料 ${itemId} · ${scene}。推荐服务已尝试记录曝光，再次提交可能影响统计与归因。`}
            disabled={blocked('IMPRESSION')}
            okText="确认额外曝光"
            onConfirm={() => send('IMPRESSION')}
          >
            <Button size="small" disabled={blocked('IMPRESSION')}>
              额外曝光
            </Button>
          </Popconfirm>
        )}
        <Button
          size="small"
          type="primary"
          ghost
          disabled={blocked('CLICK')}
          onClick={() => send('CLICK')}
        >
          回传点击
        </Button>
      </Space>

      <div role="status">
        {receipts.map((r) => (
          <div key={r.action}>
            {r.action === 'CLICK' ? '点击' : '曝光'} · {r.text}
          </div>
        ))}
        {receipts.some((r) => !r.pending) && (
          <Link to={`/user360?userId=${userId}`}>核对近期行为</Link>
        )}
      </div>
    </div>
  );
}
