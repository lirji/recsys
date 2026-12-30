import type { ReactNode } from 'react';
import { Alert, Button, Card, Empty, Spin, Tag, Typography } from 'antd';
import { toApiError } from '../../../api/client';
import { label } from './state';
export function Status({ code }: { code: string }) {
  return (
    <Tag
      color={
        ['SUCCEEDED', 'EFFECTIVE', 'CLOSED', 'POSTED', 'SETTLED', 'ACCEPTED', 'ACTIVE'].includes(
          code,
        )
          ? 'success'
          : ['UNKNOWN', 'PENDING', 'OPEN', 'QUEUED', 'REVIEW'].includes(code)
            ? 'warning'
            : ['FAILED', 'DECLINED', 'REVOKED'].includes(code)
              ? 'error'
              : 'default'
      }
    >
      {label(code)}
    </Tag>
  );
}
export function Records({
  children,
  empty = '当前条件下暂无记录',
}: {
  children: ReactNode[];
  empty?: string;
}) {
  return children.length ? (
    <div className="pilot-stack">{children}</div>
  ) : (
    <Empty description={empty} />
  );
}
export function Facts({ rows }: { rows: Record<string, ReactNode> }) {
  return (
    <dl className="pilot-facts">
      {Object.entries(rows).map(([k, v]) => (
        <div key={k}>
          <dt>{k}</dt>
          <dd>{v ?? '未提供'}</dd>
        </div>
      ))}
    </dl>
  );
}
export function Ticket({
  title,
  status,
  children,
}: {
  title: ReactNode;
  status?: ReactNode;
  children: ReactNode;
}) {
  return (
    <Card size="small">
      <div className="pilot-stack">
        <div className="catalog-links">
          <Typography.Text strong>{title}</Typography.Text>
          {status}
        </div>
        {children}
      </div>
    </Card>
  );
}
export function Loading({ q }: { q: { error: unknown; refetch: () => unknown } }) {
  return q.error ? (
    <Alert
      type="error"
      message={toApiError(q.error).message}
      action={<Button onClick={() => void q.refetch()}>重试</Button>}
    />
  ) : (
    <Spin aria-label="正在核对" />
  );
}
