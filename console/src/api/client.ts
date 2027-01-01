import axios, { AxiosError, CanceledError, type InternalAxiosRequestConfig } from 'axios';
import { clearAuth } from './auth';
import { notifyError } from './notify';
import { redirectToLogin } from './nav';
import { AUTH_MODE } from '../config/auth';
import { purgeOidcSession, resolveToken, silentRenew } from '../auth/oidc';

import {
  revokeExposureSession,
  exposureAuthScope,
  exposureEpoch,
  personalScope,
} from '../exposure/identity';
import { beginObservation, endObservation } from './observations';
import { formatError, toApiError } from './errors';
import { errorCodes } from './generated/errorCodes';

export { toApiError, type ApiErrorInfo } from './errors';

declare module 'axios' {
  interface AxiosRequestConfig {
    observation?: ReturnType<typeof beginObservation>;
    sessionEpoch?: number;
    expectedExposureScope?: string;
    expectedPersonalScope?: string;
    expectedExposureEpoch?: number;
  }
}

// 同源:baseURL 用相对路径 ''。页面/静态资源/接口都从网关 :8080(或 dev 的 Vite :5173 proxy 到 :8080)发出。
export const http = axios.create({
  baseURL: '',
  timeout: 20_000,
});

// 有 token 就带 Bearer,没有就直接发(公开只读接口无需 token)。取数按模式分派(auth/oidc.ts):
// oidc 读 oidc-client-ts 的 sessionStorage,legacy 读 localStorage —— oidc 下残留的旧 legacy token 绝不误发。
http.interceptors.request.use(async (config) => {
  config.sessionEpoch ??= exposureEpoch();
  config.observation ??= beginObservation(config.method, config.url);
  const token = await resolveToken();
  if (config.sessionEpoch !== exposureEpoch()) throw new CanceledError();
  if (
    config.expectedExposureScope !== undefined &&
    (exposureAuthScope(token) !== config.expectedExposureScope ||
      exposureEpoch() !== config.expectedExposureEpoch)
  ) {
    throw new CanceledError('身份已变化，原曝光任务停止发送');
  }
  if (
    config.expectedPersonalScope !== undefined &&
    config.expectedPersonalScope !== personalScope(token)
  )
    throw new CanceledError('登录会话已变化');
  if (token) config.headers.Authorization = `Bearer ${token}`;
  return config;
});

http.interceptors.response.use(
  (r) => {
    if (r.config.sessionEpoch !== exposureEpoch()) throw new CanceledError();
    endObservation(r.config.observation, r.status, r.data);
    return r;
  },
  async (error: AxiosError) => {
    const obsolete = () =>
      error.config?.sessionEpoch !== undefined && error.config.sessionEpoch !== exposureEpoch();
    if (obsolete()) throw new CanceledError();
    const status = error.response?.status;
    if (status === errorCodes.UNAUTHORIZED.httpStatus) {
      if (AUTH_MODE === 'oidc') {
        // 仅重试读取和带身份及固定编号的 Sandbox 回执。普通写可能已执行，不能二次发送。
        const original = error.config as
          (InternalAxiosRequestConfig & { _retried?: boolean }) | undefined;
        if (original && !original._retried) {
          original._retried = true;
          try {
            const user = await silentRenew();
            if (!obsolete() && user?.access_token) {
              const receipt =
                original.method === 'put' &&
                original.expectedExposureScope &&
                original.expectedExposureEpoch !== undefined &&
                /^\/api\/(?:sandbox\/|advertiser\/\d+\/sandbox-conversions\/)/.test(
                  original.url ?? '',
                );
              if (
                (original.method !== 'get' ||
                  /^\/api\/(feed|search-ads)(?:\?|$)/.test(original.url ?? '')) &&
                !receipt
              )
                return Promise.reject(error);
              original.headers.Authorization = `Bearer ${user.access_token}`;
              return http(original);
            }
          } catch {
            // 续期失败,落到清会话
          }
        }
        // removeUser 触发 userUnloaded → AuthProvider 置空 user → 守卫生效;再显式跳登录页。
        if (obsolete()) throw new CanceledError();
        const scope = exposureAuthScope(
          String(error.config?.headers.Authorization ?? '').replace(/^Bearer /, ''),
        );
        await purgeOidcSession();
        redirectToLogin(scope ?? 'unverified');
      } else {
        // legacy:登录页拿不到密码,无法静默重登 → 清身份 + 跳登录页。
        clearAuth();
        redirectToLogin();
      }
    } else if (status === errorCodes.FORBIDDEN.httpStatus) {
      // 对象被撤权后立刻丢弃旧历史，拒绝所有同一代迟到响应。
      if (
        /^\/api\/(?:recommend|search|search-ads|feed|behavior|user\/\d+\/(?:interests|interest-commands)|debug\/preview|console\/(?:user\/\d+|users|events|audit|analytics|catalog|access))(?:[?/]|$)/.test(
          error.config?.url ?? '',
        )
      ) {
        window.dispatchEvent(new Event('console-access-denied'));
        revokeExposureSession();
      }
      // 403 = 已登录但角色权限不足(切到低权限身份打受限页)。给全局友好提示;固定 key 去重(并发多请求只显示一条)。
      notifyError(formatError('FORBIDDEN'), 'rbac-403');
    }
    if (!axios.isCancel(error))
      endObservation(
        error.config?.observation,
        status,
        error.response?.data,
        toApiError(error).code,
        error,
      );
    return Promise.reject(error);
  },
);
