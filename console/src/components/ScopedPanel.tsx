import type { ReactNode } from 'react';
import { Alert, Button, Spin } from 'antd';
import type { ExposureIdentity } from '../api/exposure';
import { useScopedIdentity } from '../hooks/useScopedIdentity';
import { useAuth } from '../hooks/useAuth';

/** 在受限任务入口验证角色和会话；重试只解析身份，业务请求由子面板明确发起。 */
export default function ScopedPanel({
  children,
  role = 'ADMIN',
}: {
  children: (identity: ExposureIdentity) => ReactNode;
  role?: 'ADMIN' | 'ADVERTISER';
}) {
  const { user, ready, switching } = useAuth();
  const { identity, failed, retry } = useScopedIdentity(role);
  if (!ready || switching || !user?.roles.some((r) => r === 'ADMIN' || r === role)) return null;
  if (failed)
    return (
      <Alert
        type="warning"
        showIcon
        message="无法确认当前身份"
        action={<Button onClick={retry}>重新确认身份</Button>}
      />
    );
  return identity ? children(identity) : <Spin aria-label="正在确认身份" size="small" />;
}
