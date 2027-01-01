import { Button, Card, Space } from 'antd';
import { Link } from 'react-router-dom';
import { features } from '../../config/features';
import type { RecommendResponse } from '../../api/types';

function redacted(snapshot: RecommendResponse) {
  return snapshot.items.map((item, index) => ({
    position: index + 1,
    itemId: Number.isSafeInteger(item.itemId) ? String(item.itemId) : null,
    score: Number.isFinite(item.score) ? item.score : null,
  }));
}
function download(snapshot: RecommendResponse) {
  const url = URL.createObjectURL(
    new Blob([JSON.stringify(redacted(snapshot), null, 2)], { type: 'application/json' }),
  );
  const a = document.createElement('a');
  a.href = url;
  a.download = 'ranking.json';
  a.click();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}
export default function Execution({ data, side }: { data?: RecommendResponse; side?: string }) {
  if (!features.operations || !data) return null;
  const e = data.explain?.execution;
  return (
    <Card size="small" title={(side ?? '') + '执行依据'}>
      {e ? (
        <>
          <p>
            实验版本 {e.version || '未知'} · 分桶 {e.assigned || '未分桶'} · 执行标签{' '}
            {e.effective || '无'}
          </p>
          <p>
            请求排序 {e.requested} → 实际采用 {e.served} · 原因 {e.reason} · 重排参数{' '}
            {e.rerank || '默认'}
          </p>
          {e.artifact && <p style={{ overflowWrap: 'anywhere' }}>模型摘要 {e.artifact}</p>}
          {e.terms?.length > 0 && <p>本次检索词项 · {e.terms.join('、')}</p>}
        </>
      ) : (
        <p>本次缺少执行证据，无法确认实际模型或回退。</p>
      )}
      <Space wrap>
        {features.business && <Link to={'/user360?userId=' + data.userId}>查看用户画像</Link>}
        {features.registry && (
          <>
            <Link to="/features">特征版本</Link>
            <Link to="/models">模型版本</Link>
          </>
        )}
        {features.readiness && <Link to="/diagnosis">实例就绪</Link>}
        <Button onClick={() => download(data)}>导出脱敏快照</Button>
      </Space>
    </Card>
  );
}
