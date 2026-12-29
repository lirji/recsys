import { Button, Dropdown, Modal } from 'antd';
import { DownOutlined, UpOutlined, EllipsisOutlined } from '@ant-design/icons';
import { useMemo, useState } from 'react';
import {
  feedbackLabels,
  type CardItem,
  type Delivery,
  type FeedbackKind,
  type Pilot,
} from '../../api/personal';
import { usePersonalVisibility } from '../../hooks/usePersonalVisibility';
import type { PersonalIdentityState } from '../../hooks/usePersonalIdentity';
import RecommendationReason from './RecommendationReason';

interface Props {
  state: PersonalIdentityState;
  pilot: Pilot;
  item: CardItem;
  view: Delivery;
  paused: boolean;
  active: boolean;
  expanded: boolean;
  onExpand: () => void;
  onVisible: () => void;
  onDwell?: () => void;
  onBlock: (blocked: boolean) => void;
  onSaved: () => void;
}

export default function ContentCard({
  state,
  pilot,
  item,
  view,
  paused,
  active,
  expanded,
  onExpand,
  onVisible,
  onDwell,
  onBlock,
  onSaved,
}: Props) {
  const ref = usePersonalVisibility(view, active && !paused, onVisible);
  const dwellView = useMemo(() => ({ ...view, minDurationMs: 5000 }), [view]);
  const detail = usePersonalVisibility(dwellView, active && !!onDwell && expanded && !paused, () =>
    onDwell?.(),
  );
  const [confirm, setConfirm] = useState(false);
  const [menu, setMenu] = useState(false);
  const detailId = 'detail-' + item.exposureId;
  const submit = async (kind: FeedbackKind) => {
    if (!state.rules?.writable || state.busy || state.unknown) return;
    const ok = await state.commit({
      kind,
      deliveryId: view.deliveryId,
      itemId: item.itemId,
      expectedVersion: state.rules.revision,
    });
    if (ok) onSaved();
  };
  const modal = (next: boolean) => {
    setConfirm(next);
    onBlock(next);
  };
  return (
    <article className="me-row" aria-label={item.title} tabIndex={-1} data-position={item.position}>
      <div ref={ref as React.RefObject<HTMLDivElement>} className="me-object">
        <span className="me-order" aria-hidden="true">
          {String(item.position).padStart(2, '0')}
        </span>
        <div className="me-summary">
          <h3>{item.title}</h3>
          <div className="me-meta">
            {item.category && <span>{item.category}</span>}
            {item.reasonRef && active && (
              <RecommendationReason
                pilot={pilot}
                deliveryId={view.deliveryId}
                itemId={item.itemId}
                revoke={state.revoke}
              />
            )}
          </div>
        </div>
      </div>
      <div className="me-actions">
        <Button
          type={expanded ? 'default' : 'link'}
          aria-expanded={expanded}
          aria-controls={detailId}
          icon={expanded ? <UpOutlined /> : <DownOutlined />}
          onClick={onExpand}
        >
          {expanded ? '收起详情' : '查看详情'}
        </Button>
        {state.rules?.writable && active && (
          <Dropdown
            trigger={['click']}
            open={menu}
            onOpenChange={(open) => {
              setMenu(open);
              onBlock(open);
            }}
            menu={{
              items: Object.entries(feedbackLabels)
                .filter(([key]) => key !== 'LESS_CATEGORY' || !!item.category)
                .map(([key, label]) => ({ key, label, danger: key === 'BLOCK_ITEM' })),
              onClick: ({ key }) => {
                setMenu(false);
                if (key === 'BLOCK_ITEM') {
                  modal(true);
                  return;
                }
                onBlock(false);
                void submit(key as FeedbackKind);
              },
            }}
          >
            <Button loading={state.busy} disabled={!!state.unknown} icon={<EllipsisOutlined />}>
              调整推荐
            </Button>
          </Dropdown>
        )}
      </div>
      {expanded && (
        <div ref={detail as React.RefObject<HTMLDivElement>} id={detailId} className="me-detail">
          <p>{item.description.trim() || '这条内容暂时没有简介。'}</p>
          <span className="me-caption">内容编号 {item.itemId}</span>
        </div>
      )}
      <Modal
        open={confirm}
        title="屏蔽这条内容？"
        okText="确认屏蔽"
        cancelText="取消"
        okButtonProps={{ danger: true }}
        destroyOnClose
        onCancel={() => modal(false)}
        onOk={() => {
          modal(false);
          void submit('BLOCK_ITEM');
        }}
      >
        <p className="me-break">{item.title}</p>
        <p>个人推荐、搜索结果和已保存的推荐列表都会隐藏这条内容。可在“我的偏好”中撤销。</p>
      </Modal>
    </article>
  );
}
