import { AUTH_MODE } from '../config/auth';

// 只是发送前的身份隔离护栏；实际权限仍由服务端验证 JWT。
let epoch = 0;
const listeners = new Set<() => void>();
export const exposureEpoch = () => epoch;
export function onExposureRevoked(listener: () => void) {
  listeners.add(listener);
  return () => {
    listeners.delete(listener);
  };
}
/** 切换开始就撤销旧任务，不能等 React 下一次 effect 才阻止新 token 发送。 */
export function revokeExposureSession() {
  epoch += 1;
  try {
    localStorage.removeItem('recsys.console.userId');
    localStorage.removeItem('recsys.console.scene');
  } catch {
    /* 存储受限时仍继续清理内存 */
  }
  try {
    for (const key of [
      'recsys.me.commands.v1',
      'recsys.pilot.receipts.v1',
      'recsys.sandbox.delivery.v1',
      'recsys.sandbox.click.delivery.v1',
      'recsys.sandbox.conversion.delivery.v1',
      'recsys.sandbox.actions.v1',
      'recsys.sandbox.feed.v1',
      'recsys.sandbox.receipts.v1',
      'recsys.sandbox.natural.receipts.v1',
      'recsys.sandbox.natural.recommend.v1',
      'recsys.sandbox.natural.search.v1',
    ])
      sessionStorage.removeItem(key);
  } catch {
    /* 存储禁用不阻止内存撤销。 */
  }
  listeners.forEach((listener) => listener());
}
export function exposureAuthScope(token: string | null): string | null {
  if (!token) return null;
  try {
    const part = token.split('.')[1];
    const bytes = atob(part.replace(/-/g, '+').replace(/_/g, '/'));
    const claims = JSON.parse(
      new TextDecoder().decode(Uint8Array.from(bytes, (c) => c.charCodeAt(0))),
    ) as Record<string, unknown>;
    const issuer = claims.iss ?? '';
    // Casdoor 的组织由 owner 确定。同一 subject 也不能共用不同组织的回执。
    const owner = AUTH_MODE === 'oidc' ? (claims.owner ?? '') : '';
    const tenant = claims.tenant_id ?? claims.tenantId ?? '';
    if (
      typeof claims.sub !== 'string' ||
      !claims.sub ||
      claims.sub.length > 512 ||
      typeof issuer !== 'string' ||
      issuer.length > 2048 ||
      typeof owner !== 'string' ||
      owner.length > 512 ||
      typeof tenant !== 'string' ||
      tenant.length > 512
    )
      return null;
    const scope = [window.location.origin, AUTH_MODE, issuer, claims.sub, tenant];
    if (owner) scope.push(owner);
    return JSON.stringify(scope);
  } catch {
    return null;
  }
}

// 其他标签页切换 legacy token，同样不能让当前页复用旧意图。
if (typeof window !== 'undefined') {
  window.addEventListener('storage', (event) => {
    if (AUTH_MODE === 'legacy' && (event.key === 'recsys_token' || event.key === null))
      revokeExposureSession();
  });
}

/** 本人页面还须绑定已登录客户端与 sid，静默续期后不得将旧设备的请求发给新身份。 */
export function personalScope(token: string | null): string | null {
  const scope = exposureAuthScope(token);
  if (!scope || !token || AUTH_MODE !== 'oidc') return null;
  try {
    const part = token.split('.')[1];
    const bytes = atob(part.replace(/-/g, '+').replace(/_/g, '/'));
    const claims = JSON.parse(
      new TextDecoder().decode(Uint8Array.from(bytes, (c) => c.charCodeAt(0))),
    );
    const audiences = Array.isArray(claims.aud) ? [...claims.aud] : [claims.aud];
    const valid = (value: unknown) =>
      typeof value === 'string' && !!value.trim() && value.length <= 1024;
    if (
      !audiences.length ||
      !audiences.every(valid) ||
      ('azp' in claims && !valid(claims.azp)) ||
      ('sid' in claims && !valid(claims.sid))
    )
      return null;
    // 共享应用的 azp 可能只含基础应用号，受众还包含租户信息，必须同时绑定。
    return JSON.stringify([scope, audiences.sort(), claims.azp ?? null, claims.sid ?? null]);
  } catch {
    return null;
  }
}
