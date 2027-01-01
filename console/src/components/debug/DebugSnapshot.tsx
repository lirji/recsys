import { Alert } from 'antd';
import { useEffect, useRef } from 'react';
import { useSessionValue } from '../../hooks/useSessionValue';
import { Link } from 'react-router-dom';
import { useAuth } from '../../hooks/useAuth';
import { toApiError } from '../../api/errors';
import { observationId } from '../../api/observations';

export function RequestLink({ value, label = '查看请求记录' }: { value: unknown; label?: string }) {
  const { user } = useAuth();
  const record = observationId(value);
  const ref = useRef<HTMLAnchorElement>(null);
  const [position, save] = useSessionValue<number | null>('focus:' + record, null);
  useEffect(() => {
    if (position === null || !ref.current) return;
    ref.current.focus({ preventScroll: true });
    window.scrollTo(0, position);
    save(null);
  }, [position, save]);
  return record && user?.roles.includes('ADMIN') ? (
    <Link ref={ref} onClick={() => save(window.scrollY)} to="/observability" state={{ record }}>
      {label}
    </Link>
  ) : null;
}

export function DebugError({ error }: { error: unknown }) {
  const info = toApiError(error);
  return (
    <Alert
      type="error"
      showIcon
      message={info.message}
      description={
        (info.traceId || observationId(error)) && (
          <div className="catalog-links">
            {info.traceId && <span className="mono">traceId {info.traceId}</span>}
            <RequestLink value={error} />
          </div>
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
