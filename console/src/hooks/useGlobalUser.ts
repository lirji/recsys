import { createContext, useContext } from 'react';

// 全局 userId / scene:多数在线调试台共享同一个「当前用户」,顶栏改一次全站生效。持久化到 localStorage。
export interface GlobalUserCtx {
  userId: number;
  scene: string;
  setUserId: (v: number) => void;
  setScene: (v: string) => void;
}

export const GlobalUserContext = createContext<GlobalUserCtx | null>(null);

export function useGlobalUser(): GlobalUserCtx {
  const v = useContext(GlobalUserContext);
  if (!v) throw new Error('useGlobalUser must be used within GlobalUserProvider');
  return v;
}
