import { createContext, useContext } from 'react';
import type { AuthMode } from '../config/auth';
import type { AuthUser } from '../api/auth';

// 全局身份态:当前登录用户 + 登录 / 切换 / 退出。身份变化时清空会话查询和页面状态。
// 双驱动(config/auth.ts 的 AUTH_MODE):
//   legacy(默认) —— 演示登录,持久化在 localStorage,行为与接入前逐字一致;
//   oidc —— Casdoor 统一登录,会话由 oidc-client-ts 自管(sessionStorage),user 是它的内存镜像,
//           经事件(userLoaded/userUnloaded/silentRenewError)保持同步。
export interface AuthCtx {
  user: AuthUser | null;
  /** 当前认证模式(UI 据此分叉:登录页/身份切换器)。 */
  mode: AuthMode;
  /**
   * 引导完成标志:oidc 模式下从 sessionStorage 恢复会话是异步的,ready=false 期间路由守卫
   * 必须等待(渲染 loading)而不是重定向登录——否则硬刷新首帧 user 还是 null,守卫抢跑把已
   * 登录用户弹回 /login(掉登录态)。legacy 同步恢复,恒 true。
   */
  ready: boolean;
  switching: boolean;
  epoch: number;
  /** legacy 专用:演示账号登录。oidc 模式下调用是编程错误,直接抛。 */
  signIn: (username: string, password: string) => Promise<void>;
  /** oidc 专用:跳 Casdoor 授权页(returnTo 经 OIDC state 往返,回调后回原页)。 */
  signInOidc: (returnTo: string, scope?: string) => Promise<void>;
  /** oidc 专用:回调页收口——完成 code 兑换、user 落状态后才返回(防守卫竞态),返回消毒后的 returnTo。 */
  completeSignIn: () => Promise<string>;
  switchUser: (username: string) => Promise<void>;
  logout: () => void;
}

export const AuthContext = createContext<AuthCtx | null>(null);

export function useAuth(): AuthCtx {
  const v = useContext(AuthContext);
  if (!v) throw new Error('useAuth must be used within AuthProvider');
  return v;
}
