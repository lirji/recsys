import { useCallback, useEffect, useMemo, useState, type ReactNode } from 'react';
import { useQueryClient } from '@tanstack/react-query';
import {
  clearAuth,
  clearLegacyCredentials,
  getCurrentUser,
  login,
  type AuthUser,
} from '../api/auth';
import { AUTH_MODE } from '../config/auth';
import {
  getUserManager,
  purgeOidcSession,
  sanitizeReturnTo,
  userFromCasdoorToken,
} from '../auth/oidc';
import { redirectToLogin } from '../api/nav';
import { ClientError } from '../api/errors';
import {
  personalScope,
  exposureAuthScope,
  revokeExposureSession,
  onExposureRevoked,
  exposureEpoch,
} from '../exposure/identity';

import { closeSessionOnExit } from '../exposure/sessionExit';
import { AuthContext, type AuthCtx } from './useAuth';

export function AuthProvider({ children }: { children: ReactNode }) {
  const queryClient = useQueryClient();
  // legacy 初值从 localStorage 读(刷新保持登录);oidc 初值 null,由 bootstrap effect 从 oidc 存储恢复。
  const [user, setUser] = useState<AuthUser | null>(() =>
    AUTH_MODE === 'legacy' ? getCurrentUser() : null,
  );
  // legacy 同步恢复即就绪;oidc 等 bootstrap(异步读 sessionStorage)完成才就绪。
  const [ready, setReady] = useState(AUTH_MODE === 'legacy');
  const [switching, setSwitching] = useState(false);

  const [epoch, setEpoch] = useState(exposureEpoch);
  useEffect(
    () =>
      onExposureRevoked(() => {
        // 清除而非失效，避免旧页面用新凭据重新发出有曝光副作用的请求。
        queryClient.clear();
        setEpoch(exposureEpoch());
        if (AUTH_MODE === 'legacy') setUser(getCurrentUser());
      }),
    [queryClient],
  );

  // —— oidc:启动引导 + 事件同步(单一状态源 = oidc-client-ts 存储,这里只做镜像) ——
  useEffect(() => {
    if (AUTH_MODE !== 'oidc') return;
    // R1:进入 oidc 模式即清 legacy 三键,残留旧 token 既不误发(resolveToken 已隔离)也不残留。
    clearLegacyCredentials();
    let disposed = false;
    let cleanup: (() => void) | null = null;
    getUserManager()
      .then((um) => {
        if (disposed) return;
        let knownScope: string | null = null;
        let knownUser: string | undefined;
        const onLoaded = (u: { access_token?: string }) => {
          const scope =
            personalScope(u.access_token ?? null) ?? exposureAuthScope(u.access_token ?? null);
          // 同主体续期保留队列；跨主体在通知 React 前撤销，阻止旧请求/迟到 ACK。
          const next = userFromCasdoorToken(u.access_token);
          const identity = JSON.stringify(next);
          if (knownUser && (knownScope !== scope || knownUser !== identity))
            revokeExposureSession();
          knownUser = identity;
          knownScope = scope;
          setUser(next);
        };
        // 刷新恢复:有未过期存储会话则直接建镜像;过期/坏 token 不建会话(401 单飞续期兜底)。
        // 无论恢复与否,恢复动作完成后才置 ready —— 守卫在此之前不得重定向(掉登录态 bug 的根因)。
        um.getUser()
          .then((u) => {
            if (!disposed && u && !u.expired) onLoaded(u);
          })
          .catch(() => {})
          .finally(() => {
            if (!disposed) setReady(true);
          });
        const onUnloaded = () => {
          revokeExposureSession();
          setUser(null);
        };
        um.events.addUserLoaded(onLoaded);
        um.events.addUserUnloaded(onUnloaded);
        um.events.addSilentRenewError(onUnloaded);
        cleanup = () => {
          um.events.removeUserLoaded(onLoaded);
          um.events.removeUserUnloaded(onUnloaded);
          um.events.removeSilentRenewError(onUnloaded);
        };
      })
      .catch(() => {
        // UserManager 装载失败(如配置/网络):放行到登录页给可读错误,不能卡在 loading。
        if (!disposed) setReady(true);
      });
    return () => {
      disposed = true;
      cleanup?.();
    };
  }, []);

  // 登录页调用(legacy):登录前撤销旧会话，成功后显示当前身份。
  const signIn = useCallback(async (username: string, password: string) => {
    if (AUTH_MODE !== 'legacy') throw new ClientError('AUTH_MODE_UNSUPPORTED');
    await login(username, password);
    setUser(getCurrentUser());
  }, []);

  // 登录页调用(oidc):整页跳 Casdoor 授权,returnTo 塞进 OIDC state 往返。
  const signInOidc = useCallback(async (returnTo: string, scope?: string) => {
    const um = await getUserManager();
    await um.signinRedirect({ state: { returnTo, ...(scope ? { scope } : {}) } });
  }, []);

  // 回调页调用(oidc):兑换 code → 派生身份 → setUser 之后才返回,CallbackPage 再导航(防 RequireAuth 弹回)。
  const completeSignIn = useCallback(async (): Promise<string> => {
    const um = await getUserManager();
    const oidcUser = await um.signinRedirectCallback();
    const derived = userFromCasdoorToken(oidcUser.access_token);
    if (!derived) {
      // 坏 token 不建会话(幽灵登录防护):清掉库里刚写入的会话再报错。
      await purgeOidcSession();
      throw new ClientError('OIDC_TOKEN_INVALID');
    }
    setUser(derived);
    queryClient.clear();
    const state = oidcUser.state as { returnTo?: unknown; scope?: string } | undefined;
    if (state?.scope && state.scope !== exposureAuthScope(oidcUser.access_token)) return '/';
    return sanitizeReturnTo(state?.returnTo) ?? '/overview';
  }, [queryClient]);

  // 顶栏切换 = 以另一 demo 用户重登(legacy 专属;oidc 下切换行已隐藏,防御性 no-op)。
  const switchUser = useCallback(async (username: string) => {
    if (AUTH_MODE !== 'legacy') return;
    setSwitching(true);
    try {
      clearAuth();
      setUser(null);
      await login(username, username); // 密码 = 用户名
      setUser(getCurrentUser());
    } finally {
      setSwitching(false); // 成功/失败都复位
    }
  }, []);

  // 退出。legacy:清身份态 → user=null,路由守卫拦回登录页(调用方负责导航,现状不变)。
  // oidc:直接 signoutRedirect(库内部自取 id_token_hint 并 removeUser,先手动清会丢 hint 导致
  // Casdoor 端会话不结束、下次登录被 SSO 秒登);失败才兜底本地清 + 经 nav holder 跳登录
  // (AuthProvider 在 Router 外,拿不到 useNavigate)。导航全权在此,AppLayout 不再补 navigate。
  const logout = useCallback(() => {
    if (AUTH_MODE === 'legacy') {
      clearAuth();
      setUser(null);
      return;
    }
    // 立即卸载受保护页面，但保留 OIDC 管理器的登出凭据供重定向使用。
    const closing = closeSessionOnExit();
    setUser(null);
    revokeExposureSession();
    void (async () => {
      try {
        await closing;
        const um = await getUserManager();
        await um.signoutRedirect();
      } catch {
        await purgeOidcSession();
        clearAuth();
        setUser(null);
        redirectToLogin();
      }
    })();
  }, []);

  const value = useMemo<AuthCtx>(
    () => ({
      user,
      mode: AUTH_MODE,
      ready,
      switching,
      epoch,
      signIn,
      signInOidc,
      completeSignIn,
      switchUser,
      logout,
    }),
    [user, ready, switching, epoch, signIn, signInOidc, completeSignIn, switchUser, logout],
  );

  return <AuthContext.Provider value={value}>{children}</AuthContext.Provider>;
}
