import { beginExperienceRead, endExperienceRead, resetExperience } from './experience';
import { onExposureRevoked } from '../exposure/identity';

const endpoints = new Map(
  Object.entries({
    '/api/recommend': '推荐',
    '/api/search': '搜索',
    '/api/search-ads': '搜索广告',
    '/api/feed': '混排 Feed',
    '/api/query/parse': 'Query 理解',
    '/api/experiment': '实验配置',
    '/api/advertiser': '广告主目录',
    '/api/console/items': '物料标题',
    '/api/console/system/health': '服务健康',
    '/api/console/system/metrics': '实时指标',
    '/api/console/system/overview': '系统总览',
    '/api/console/alerts': '告警',
    '/api/console/diagnosis': '诊断',
    '/api/console/system/ops': '作业状态',
    '/api/console/report/index': '报表索引',
    '/api/console/report/file': '读取报表',
  }),
);
export type Observation = {
  id: string;
  name: string;
  endedAt: number;
  duration: number;
  status?: number;
  code?: string;
  traceId?: string;
  requestId?: string;
};
const detailNames: [RegExp, string][] = [
  [/^\/api\/advertiser\/[1-9]\d*$/, '广告主详情'],
  [/^\/api\/advertiser\/[1-9]\d*\/report$/, '广告主报表'],
  [/^\/api\/advertiser\/[1-9]\d*\/ad$/, '广告列表'],
  [/^\/api\/advertiser\/ad\/[1-9]\d*(?:\/creative|\/bidword)?$/, '广告详情'],
];
type Start = {
  generation: number;
  name: string;
  started: number;
  read: ReturnType<typeof beginExperienceRead>;
};
// 到 history.state 的只是一段文档内随机编号。弱引用不持有原始 DTO、错误或请求参数。
const instance = Array.from(crypto.getRandomValues(new Uint32Array(3))).join('-');
let bindings = new WeakMap<object, string>();
export function observationId(data: unknown) {
  return admin && data && typeof data === 'object' ? bindings.get(data) : undefined;
}

export function forwardObservation<T extends object>(source: unknown, target: T): T {
  const id = observationId(source);
  if (id) bindings.set(target, id);
  return target;
}

let generation = 0,
  serial = 0,
  admin = false;
let snapshot: { paused: boolean; rows: Observation[] } = { paused: false, rows: [] };
const listeners = new Set<() => void>();
export const observations = () => snapshot;
export function subscribe(fn: () => void) {
  listeners.add(fn);
  return () => {
    listeners.delete(fn);
  };
}
function publish(next: typeof snapshot) {
  snapshot = next;
  listeners.forEach((fn) => fn());
}
export function clearObservations() {
  resetExperience(snapshot.paused, true);
  generation++;
  publish({ ...snapshot, rows: [] });
}
export function pauseObservations(paused: boolean) {
  resetExperience(paused, false);
  generation++;
  publish({ ...snapshot, paused });
}
export function observeAsAdmin(allowed: boolean) {
  if (admin === allowed) return;
  admin = allowed;
  bindings = new WeakMap();
  generation++;
  publish({ paused: false, rows: [] });
}
onExposureRevoked(() => observeAsAdmin(false));

/** 仅采集白名单读取。既不保存 URL、头、请求体，也不引用原始响应。 */
export function beginObservation(method?: string, url?: string): Start | undefined {
  const name = url && (endpoints.get(url) ?? detailNames.find(([re]) => re.test(url))?.[1]);
  if (admin && name && method === 'get' && !snapshot.paused)
    return { generation, name, started: performance.now(), read: beginExperienceRead() };
}
const clean = (v: unknown) =>
  typeof v === 'string' && /^[a-zA-Z0-9_-]{1,128}$/.test(v) ? v : undefined;
export function endObservation(
  start: Start | undefined,
  status: number | undefined,
  data: unknown,
  code?: string,
  error?: unknown,
) {
  if (!start || start.generation !== generation || !admin || snapshot.paused) return;
  const body = data as { traceId?: unknown; requestId?: unknown } | null;
  const row: Observation = {
    id: instance + '-' + ++serial,
    name: start.name,
    endedAt: Date.now(),
    duration: Math.round(performance.now() - start.started),
    status,
    code: clean(code),
    traceId: clean(body?.traceId),
    requestId: clean(body?.requestId),
  };
  for (const value of [data, error]) {
    if (value && typeof value === 'object') bindings.set(value, row.id);
  }
  endExperienceRead(start.read, row.duration, status);
  publish({ paused: false, rows: [row, ...snapshot.rows].slice(0, 100) });
}
export const traceCandidate = (id?: string) => !!id && /^(?!0{32}$)[a-f\d]{32}$/i.test(id);

export function grafanaLink(
  target: 'online' | 'ads' | 'trace',
  id?: string,
  base = import.meta.env.VITE_GRAFANA_URL,
) {
  if (!base) return;
  try {
    const u = new URL(base);
    if (u.username || u.password || u.search || u.hash) return;
    if (
      u.protocol !== 'https:' &&
      !(u.protocol === 'http:' && ['localhost', '127.0.0.1', '[::1]'].includes(u.hostname))
    )
      return;
    u.pathname =
      u.pathname.replace(/\/+$/, '') + (target === 'trace' ? '/explore' : '/d/recsys-' + target);
    if (target === 'trace') {
      if (!traceCandidate(id)) return;
      u.searchParams.set('schemaVersion', '1');
      u.searchParams.set(
        'panes',
        JSON.stringify({
          rec: {
            datasource: 'tempo',
            queries: [
              {
                refId: 'A',
                datasource: { type: 'tempo', uid: 'tempo' },
                queryType: 'traceql',
                query: id,
              },
            ],
            range: { from: 'now-1h', to: 'now' },
          },
        }),
      );
    }
    return u.href;
  } catch {
    return;
  }
}
