import { Alert } from 'antd';
import { Link } from 'react-router-dom';
import { useAuth } from '../../hooks/useAuth';
import { toApiError } from '../../api/errors';
import { observations } from '../../api/observations';

export function DebugError({ error }: { error: unknown }) {
  const { user } = useAuth();
  const info = toApiError(error);
  const row = info.traceId && observations().rows.find((r) => r.traceId === info.traceId);
  return (
    <Alert
      type="error"
      showIcon
      message={info.message}
      description={
        info.traceId && (
          <span className="mono">
            traceId {info.traceId}{' '}
            {user?.roles.includes('ADMIN') && (
              <Link to="/observability" state={{ record: row && row.id }}>
                查看请求记录
              </Link>
            )}
          </span>
        )
      }
    />
  );
}

export function DebugSnapshot({
  applied,
  dirty,
}: {
  applied: { userId: number; scene?: string; q?: string; size?: number; slots?: number };
  dirty: boolean;
}) {
  return (
    <div className="debug-snapshot">
      <span>
        本次请求 · 用户 {applied.userId}
        {applied.scene && ' · ' + applied.scene}
        {applied.q && ' · “' + applied.q + '”'}
        {applied.size && ' · ' + applied.size + ' 条'}
        {applied.slots && ' · ' + applied.slots + ' 个广告位'}
      </span>
      {dirty && <b>参数已修改，运行后生效</b>}
    </div>
  );
}
