import { Card, Space } from 'antd';
import { Link, useLocation } from 'react-router-dom';
import { useRead, type Row } from './api';
import { Evidence } from './Business';
export default function ProfileHistory({ id }: { id: number }) {
  const history = useRead<{ item: Row; related: Row[]; changes: Row[] }>(
    'users/' + id + '/history',
  );
  const batch = new URLSearchParams(useLocation().search).get('batch') ?? '';
  const data = history.data;
  return (
    <div className="pilot-stack business-timeline">
      <Card size="small" title="兴趣与相似用户">
        {history.isError || (data && data.item.id !== String(id)) ? (
          '兴趣来源不可用'
        ) : !data ? (
          '正在读取'
        ) : (
          <Space wrap>
            <span>
              当前 v{data.item.version} · {data.item.time} · 暂无历史快照
            </span>
            <Link to={'/user-interests?userId=' + id}>管理兴趣</Link>
            <Link to={'/recommend?userId=' + id}>推荐诊断</Link>
            {data.related
              .filter((r) => Number.isSafeInteger(Number(r.id)))
              .map((r) => (
                <Link key={r.id} to={'/user360?userId=' + r.id}>
                  同兴趣用户 {r.id}
                </Link>
              ))}
          </Space>
        )}
        {data?.item.id === String(id) && !!data.changes?.length && (
          <details>
            <summary>我的近期兴趣变更</summary>
            {data.changes.map((r) => (
              <p key={r.commandId}>
                {r.updatedAt} · v{r.before} → v{r.version}
              </p>
            ))}
          </details>
        )}
      </Card>
      <Evidence userId={String(id)} batch={batch} />
    </div>
  );
}
