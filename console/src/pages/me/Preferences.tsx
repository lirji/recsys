import { useState } from 'react';
import { Button, Empty, Modal, Tag } from 'antd';
import { Link } from 'react-router-dom';
import { LeftOutlined } from '@ant-design/icons';
import PageHeader from '../../components/PageHeader';
import { usePersonalIdentity } from '../../hooks/usePersonalIdentity';
import { type Preferences as Rules, type FeedbackKind } from '../../api/personal';
import { PersonalStatus } from './PersonalStatus';

const ruleNames: Record<FeedbackKind, string> = {
  BLOCK_ITEM: '已屏蔽',
  LESS_CATEGORY: '减少这类内容',
  NOT_INTERESTED: '不感兴趣',
};
type Rule = Rules['items'][number];
const target = (r: Rule) => (r.targetType === 'ITEM' ? '内容编号 ' + r.target : '类别 ' + r.target);

export default function Preferences() {
  const state = usePersonalIdentity();
  const [selected, setSelected] = useState<Rule>();
  const remove = async () => {
    if (!selected || !state.rules?.writable) return;
    setSelected(undefined);
    await state.commit({
      kind: 'REVOKE',
      ruleId: selected.ruleId,
      expectedVersion: state.rules.revision,
    });
  };
  return (
    <main className="obs-page me-page">
      <PageHeader
        title="我的偏好"
        description="这些调整只影响你的个人推荐与搜索。撤销后，新推荐会采用更新后的偏好。"
        extra={
          <Link to="/me/feed">
            <LeftOutlined /> 返回推荐
          </Link>
        }
      />
      <PersonalStatus state={state} />
      {state.rules && (
        <section className="obs-panel" aria-label="生效中的偏好">
          <div className="me-bar">
            <h2>生效中的偏好</h2>
            <span className="me-caption">
              {state.rules.writable ? '可撤销' : '只读'} · 版本 {state.rules.revision}
            </span>
          </div>
          {!state.rules.items.length ? (
            <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="暂无生效中的偏好">
              <Link to="/me/feed">浏览推荐</Link>
            </Empty>
          ) : (
            <div className="me-list">
              {state.rules.items.map((r) => (
                <article key={r.ruleId} className="me-row">
                  <div className="me-summary">
                    <h3>{target(r)}</h3>
                    <div className="me-meta">
                      <Tag>{ruleNames[r.kind]}</Tag>
                      <span>
                        {r.expiresAt
                          ? '有效至 ' +
                            new Date(r.expiresAt).toLocaleString('zh-CN', { hour12: false })
                          : '长期有效'}
                      </span>
                    </div>
                  </div>
                  {state.rules?.writable && (
                    <div className="me-actions">
                      <Button
                        disabled={!!state.unknown || state.busy}
                        onClick={() => setSelected(r)}
                      >
                        {r.kind === 'BLOCK_ITEM' ? '撤销屏蔽' : '撤销偏好'}
                      </Button>
                    </div>
                  )}
                </article>
              ))}
            </div>
          )}
          {state.rules.nextCursor && (
            <Button loading={state.busy} onClick={() => void state.more()}>
              加载更多
            </Button>
          )}
        </section>
      )}
      <Modal
        open={!!selected && !!state.rules}
        title="撤销这条偏好？"
        okText="确认撤销"
        cancelText="取消"
        onCancel={() => setSelected(undefined)}
        onOk={() => void remove()}
      >
        {selected && (
          <p className="me-break">
            {target(selected)} · {ruleNames[selected.kind]}
          </p>
        )}
        <p>撤销后，这条限制将不再生效。</p>
      </Modal>
    </main>
  );
}
