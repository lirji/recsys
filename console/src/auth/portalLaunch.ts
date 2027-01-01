export interface PortalLaunch {
  returnTo: string;
}

/** 只接受站内单斜杠绝对路径，拒绝开放重定向和路径解析歧义。 */
export function sanitizeInternalPath(raw: unknown): string | null {
  if (typeof raw !== 'string' || !raw.startsWith('/') || raw.startsWith('//')) return null;
  if (
    raw.includes('\\') ||
    [...raw].some((character) => {
      const code = character.codePointAt(0) ?? 0;
      return code <= 0x1f || code === 0x7f;
    })
  )
    return null;
  const path = raw.split(/[?#]/)[0];
  if (
    !/^\/(?:[a-zA-Z0-9_-]+(?:\/[a-zA-Z0-9_-]+)*)?$/.test(path) ||
    !/^\/(?:strategies|search-ops|recommendation-quality|dashboard|events|audit|users|items(?:\/[1-9]\d*)?|overview|recommend|search|search-ads|ad-reviews|feed|query|recall-lab|strategy-lab|user-interests|user360|experiment|bucket-board|observability|alerts|diagnosis|ops(?:\/runs\/[\w-]+)?|(?:features|models)(?:\/[\w-]+\/versions\/[\w-]+)?|reports(?:\/[\w-]+)?|me\/(?:feed|preferences|search)|advertiser(?:\/ad\/[1-9]\d*|\/[1-9]\d*(?:\/(?:ads|report|simulation|conversions|finance|campaigns(?:\/[\w-]+(?:\/groups\/[\w-]+)?)?))?)?)?$/.test(
      path,
    )
  )
    return null;
  const params = new URL(raw, 'https://console.invalid').searchParams;
  const safe = new URLSearchParams();
  for (const key of [
    'tab',
    'file',
    'page',
    'size',
    'scene',
    'userId',
    'category',
    'sort',
    'from',
    'to',
    'status',
    'slots',
    'mode',
    'metric',
    'end',
    'basis',
  ]) {
    const value = params.get(key);
    if (
      params.getAll(key).length === 1 &&
      value &&
      value.length <= 200 &&
      !Array.from(value).some((c) => c.charCodeAt(0) < 32)
    )
      safe.set(key, value);
  }
  if (['/events', '/user360'].includes(path) || path.startsWith('/items/')) {
    for (const key of ['date', 'batch', 'itemId']) {
      const value = params.get(key);
      if (value && params.getAll(key).length === 1 && /^[a-zA-Z0-9_-]{1,64}$/.test(value))
        safe.set(key, value);
    }
  }
  return path + (safe.size ? '?' + safe : '') + (raw.endsWith('#top') ? '#top' : '');
}

/** 仅显式 portal auto 请求触发；普通 /login 保持人工点击。 */
export function resolvePortalLaunch(search: string): PortalLaunch | null {
  const query = new URLSearchParams(search);
  if (query.getAll('source').length !== 1 || query.get('source') !== 'portal') return null;
  if (query.getAll('auto').length !== 1 || query.get('auto') !== '1') return null;
  if (query.getAll('returnTo').length > 1) return null;
  return { returnTo: sanitizeInternalPath(query.get('returnTo')) ?? '/overview' };
}

/** 路由历史不留原查询、回执、业务状态或第三方跳转字段。 */
export function loginOrigin(location: { pathname: string; search: string; hash: string }) {
  const target = sanitizeInternalPath(location.pathname + location.search + location.hash) ?? '/';
  const { pathname, search, hash } = new URL(target, 'https://console.invalid');
  return { pathname, search, hash };
}
