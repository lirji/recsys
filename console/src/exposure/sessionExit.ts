import { resolveToken } from '../auth/oidc';
import { personalScope, onExposureRevoked } from './identity';

let open: { binding: string; ref: string } | undefined;
export function trackSession(binding: string, ref: string | undefined) {
  open = ref ? { binding, ref } : undefined;
}
onExposureRevoked(() => {
  open = undefined;
});

/** 登出立即卸载页面。只对原身份尝试一次有界关闭，网络失败时依赖服务端到期，不阻止退出。 */
export async function closeSessionOnExit() {
  const previous = open;
  open = undefined;
  if (!previous) return;
  const control = new AbortController(),
    timer = setTimeout(() => control.abort(), 1200);
  try {
    const token = await resolveToken();
    if (!token || personalScope(token) !== previous.binding) return;
    await fetch('/api/me/sessions/' + crypto.randomUUID(), {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json', Authorization: 'Bearer ' + token },
      cache: 'no-store',
      signal: control.signal,
      redirect: 'error',
      credentials: 'same-origin',
      body: JSON.stringify({ action: 'CLOSE', sessionRef: previous.ref }),
    });
  } catch {
    /* 到期和撤权由服务端兜底。 */
  } finally {
    clearTimeout(timer);
  }
}
