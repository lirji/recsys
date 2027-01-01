import { useAuth } from './useAuth';
import { useMemo, useState, type ReactNode } from 'react';

import { GlobalUserContext, type GlobalUserCtx } from './useGlobalUser';

export function GlobalUserProvider({ children }: { children: ReactNode }) {
  const { epoch } = useAuth();
  return <DebugContext key={epoch}>{children}</DebugContext>;
}
function DebugContext({ children }: { children: ReactNode }) {
  // 调试对象只留在本标签的登录会话内，避免跨组织恢复上一次操作。
  const [userId, setUserId] = useState(1);
  const [scene, setScene] = useState('feed');
  const value = useMemo<GlobalUserCtx>(
    () => ({ userId, scene, setUserId, setScene }),
    [userId, scene],
  );

  return <GlobalUserContext.Provider value={value}>{children}</GlobalUserContext.Provider>;
}
