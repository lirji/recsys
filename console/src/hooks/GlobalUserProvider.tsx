import {useAuth} from './useAuth';
import { useMemo, useState, type ReactNode } from 'react';

import { GlobalUserContext, type GlobalUserCtx } from './useGlobalUser';

const LS_USER = 'recsys.console.userId';
const LS_SCENE = 'recsys.console.scene';

export function GlobalUserProvider({ children }: { children: ReactNode }) {
  const {epoch}=useAuth();
  return <DebugContext key={epoch}>{children}</DebugContext>;
}
function DebugContext({children}:{children:ReactNode}){
  const [userId, setUserIdState] = useState<number>(() => {
    const raw = localStorage.getItem(LS_USER);
    const n = raw ? Number(raw) : 1;
    return Number.isSafeInteger(n) && n > 0 ? n : 1;
  });
  const [scene, setSceneState] = useState<string>(() => localStorage.getItem(LS_SCENE) ?? 'feed');

  const value = useMemo<GlobalUserCtx>(
    () => ({
      userId,
      scene,
      setUserId: (v) => {
        setUserIdState(v);
        localStorage.setItem(LS_USER, String(v));
      },
      setScene: (v) => {
        setSceneState(v);
        localStorage.setItem(LS_SCENE, v);
      },
    }),
    [userId, scene],
  );

  return <GlobalUserContext.Provider value={value}>{children}</GlobalUserContext.Provider>;
}
