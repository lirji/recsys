import { resolveToken } from '../auth/oidc';
import { features } from '../config/features';
import { exposureAuthScope, exposureEpoch, onExposureRevoked } from '../exposure/identity';
import { experienceTemplate } from './nav';

export const metricNames = {
  LCP: '最大内容绘制',
  INP: '交互到下一帧',
  CLS: '累积布局偏移',
  navigation: '站内切换',
  firstRead: '首个业务读取',
  http: '接口往返',
  renderError: '渲染错误',
} as const;
export const bucketNames = {
  lt100: '< 100 ms',
  lt500: '100 – < 500 ms',
  lt1000: '500 ms – < 1 s',
  lt2500: '1 – < 2.5 s',
  lt4000: '2.5 – < 4 s',
  ge4000: '≥ 4 s',
  clsLow: '< 0.1',
  clsMid: '0.1 – < 0.25',
  clsHigh: '≥ 0.25',
  error: '发生异常',
} as const;
export const resultNames = {
  ok: '完成',
  client: 'HTTP 4xx',
  server: 'HTTP 5xx',
  network: '无响应',
  render: '渲染异常',
} as const;
type Metric = keyof typeof metricNames;
type Bucket = keyof typeof bucketNames;
type Result = keyof typeof resultNames;
export type ExperienceSample = {
  routeTemplate: string;
  metric: Metric;
  resultClass: Result;
  valueBucket: Bucket;
  deviceClass: 'mobile' | 'desktop';
};
export const localLimit = 200;
type State = {
  samples: ExperienceSample[];
  vitals: 'off' | 'unavailable' | 'waiting' | 'observing' | 'ended';
  transfer: 'off' | 'excluded' | 'ready' | 'sending' | 'received' | 'discarded' | 'denied';
};
const initial = (): State => ({
  samples: [],
  vitals: features.vitals ? 'waiting' : 'off',
  transfer: features.experienceSend ? 'excluded' : 'off',
});
let state = initial();
const listeners = new Set<() => void>();
export const experienceSnapshot = () => state;
export function subscribeExperience(fn: () => void) {
  listeners.add(fn);
  return () => {
    listeners.delete(fn);
  };
}
function publish(patch: Partial<State>) {
  state = { ...state, ...patch };
  listeners.forEach((fn) => fn());
}

export function valueBucket(metric: Metric, value: number): Bucket {
  if (metric === 'renderError') return 'error';
  if (metric === 'CLS') return value < 0.1 ? 'clsLow' : value < 0.25 ? 'clsMid' : 'clsHigh';
  return value < 100
    ? 'lt100'
    : value < 500
      ? 'lt500'
      : value < 1000
        ? 'lt1000'
        : value < 2500
          ? 'lt2500'
          : value < 4000
            ? 'lt4000'
            : 'ge4000';
}
type Visit = {
  id: number;
  routeTemplate: string;
  start: number;
  navigation: boolean;
  firstRead: boolean;
};
type Read = { id: number; routeTemplate: string; generation: number };
let visit: Visit | undefined;
let visits = 0;
let generation = 0;
let admin = false;
let paused = false;
let documentStarted = false;
let sampled = false;
let denied = false;
let hidden = false;
let access: Promise<string | null> | undefined;
let queue: ExperienceSample[] = [];
let sending: AbortController | undefined;

function add(routeTemplate: string, metric: Metric, value: number, resultClass: Result = 'ok') {
  if (!admin || paused || !Number.isFinite(value) || value < 0) return;
  const sample: ExperienceSample = {
    routeTemplate,
    metric,
    resultClass,
    valueBucket: valueBucket(metric, value),
    deviceClass: window.innerWidth < 768 ? 'mobile' : 'desktop',
  };
  if (access && !hidden) {
    queue.push(sample);
    if (queue.length > 20) queue.shift();
  }
  publish({ samples: [sample, ...state.samples].slice(0, localLimit) });
}

// 与业务请求彻底隔离。丢弃失败的批次，禁止自动续期、跳转、重放或通知。
async function flush() {
  if (hidden || !access || !admin || paused) return;
  hidden = true;
  const batch = queue;
  queue = [];
  if (!batch.length || sending || !navigator.onLine) {
    if (batch.length && !sending) publish({ transfer: 'discarded' });
    return;
  }
  const epoch = exposureEpoch();
  const controller = new AbortController();
  sending = controller;
  let received = false;
  const timeout = window.setTimeout(() => controller.abort(), 5000);
  publish({ transfer: 'sending' });
  try {
    const [scope, token] = await Promise.all([access, resolveToken()]);
    if (
      !scope ||
      !token ||
      controller.signal.aborted ||
      epoch !== exposureEpoch() ||
      exposureAuthScope(token) !== scope ||
      !admin ||
      paused ||
      ['/login', '/callback'].includes(window.location.pathname)
    )
      return;
    const response = await fetch('/api/console/experience/batches', {
      method: 'POST',
      headers: { Authorization: 'Bearer ' + token, 'Content-Type': 'application/json' },
      cache: 'no-store',
      mode: 'same-origin',
      credentials: 'omit',
      referrerPolicy: 'no-referrer',
      redirect: 'error',
      keepalive: true,
      signal: controller.signal,
      body: JSON.stringify({
        events: batch.map(({ routeTemplate, metric, resultClass, valueBucket, deviceClass }) => ({
          build: features.buildId,
          routeTemplate,
          metric,
          resultClass,
          valueBucket,
          deviceClass,
          sampleRate: features.sampleRate,
        })),
      }),
    });
    if (controller.signal.aborted || sending !== controller) return;
    if (response.status === 401 || response.status === 403) {
      // 拒绝采集权限时，只关停本会话的传输，不触碰业务登录和本地诊断。
      denied = true;
      queue = [];
      access = undefined;
      document.removeEventListener('visibilitychange', visibility);
      window.removeEventListener('pagehide', leave);
    }
    received = response.status === 200 || response.status === 204;
  } catch {
    // 离线、限流、身份失效等都不影响当前页面。
  } finally {
    window.clearTimeout(timeout);
    if (sending === controller) {
      sending = undefined;
      publish({ transfer: denied ? 'denied' : received ? 'received' : 'discarded' });
    }
  }
}

function visibility() {
  if (document.visibilityState === 'hidden') void flush();
  else hidden = false;
}
function leave() {
  void flush();
}
function restore(event: PageTransitionEvent) {
  if (event.persisted) resetSession();
}
function listen() {
  if (!admin || paused) return;
  window.addEventListener('pageshow', restore);
  if (denied) {
    publish({ transfer: 'denied' });
    return;
  }
  if (!sampled) return;
  hidden = document.visibilityState === 'hidden';
  access = resolveToken()
    .then(exposureAuthScope)
    .catch(() => null);
  document.addEventListener('visibilitychange', visibility);
  window.addEventListener('pagehide', leave);
  publish({ transfer: 'ready' });
}
function stop() {
  generation++;
  visit = undefined;
  access = undefined;
  queue = [];
  sending?.abort();
  sending = undefined;
  document.removeEventListener('visibilitychange', visibility);
  window.removeEventListener('pagehide', leave);
  window.removeEventListener('pageshow', restore);
}
function resetSession() {
  stop();
  admin = false;
  paused = false;
  sampled = false;
  denied = false;
  documentStarted = true;
  publish({ ...initial(), vitals: features.vitals ? 'ended' : 'off' });
}
onExposureRevoked(resetSession);

export function resetExperience(pause: boolean, clear: boolean) {
  if (!admin) return;
  const route = visit;
  stop();
  paused = pause;
  if (route) visit = { ...route, id: ++visits, navigation: false, firstRead: false };
  publish({
    ...initial(),
    samples: clear ? [] : state.samples,
    vitals: features.vitals ? 'ended' : 'off',
  });
  listen();
}

async function startVitals(routeTemplate: string, owner: number) {
  const current = () => admin && !paused && generation === owner;
  try {
    const vitals = await import('web-vitals');
    if (!current()) return;
    // 每份文档只注册一遍。库没有解绑接口，旧闭包仅捕获固定模板和代次，不保留原始条目。
    const seen = new Set<Metric>();
    const report =
      (metric: 'LCP' | 'INP' | 'CLS') =>
      ({ value, navigationType }: { value: number; navigationType: string }) => {
        if (!current() || seen.has(metric) || navigationType === 'back-forward-cache') return;
        seen.add(metric);
        add(routeTemplate, metric, value);
      };
    vitals.onLCP(report('LCP'));
    vitals.onINP(report('INP'));
    vitals.onCLS(report('CLS'));
    publish({ vitals: 'observing' });
  } catch {
    if (current()) publish({ vitals: 'unavailable' });
  }
}

/** 只在认证就绪后的路由提交时调用，不含查询串。StrictMode 重挂、账户切换均不重复注册文档指标。 */
export function visitExperience(pathname: string, allowed: boolean) {
  const first = !documentStarted;
  documentStarted = true;
  if (!allowed || pathname === '/login' || pathname === '/callback') {
    if (admin) resetSession();
    return;
  }
  const routeTemplate = experienceTemplate(pathname);
  if (!admin) {
    admin = true;
    sampled = features.experienceSend && Math.random() < features.sampleRate;
    listen();
    if (features.vitals) {
      if (first && routeTemplate) void startVitals(routeTemplate, generation);
      else publish({ vitals: 'unavailable' });
    }
  }
  visit = routeTemplate
    ? {
        id: ++visits,
        routeTemplate,
        start: performance.now(),
        navigation: !first && !paused,
        firstRead: !paused,
      }
    : undefined;
}

export function routeReady(pathname: string) {
  if (!visit?.navigation || visit.routeTemplate !== experienceTemplate(pathname)) return;
  visit.navigation = false;
  add(visit.routeTemplate, 'navigation', performance.now() - visit.start);
}
export function recordRenderError() {
  if (visit) add(visit.routeTemplate, 'renderError', 0, 'render');
}

export function beginExperienceRead(): Read | undefined {
  return admin && !paused && visit
    ? { id: visit.id, routeTemplate: visit.routeTemplate, generation }
    : undefined;
}
export function endExperienceRead(read: Read | undefined, duration: number, status?: number) {
  if (!read || read.generation !== generation || !admin || paused) return;
  const result = !status ? 'network' : status >= 500 ? 'server' : status >= 400 ? 'client' : 'ok';
  add(read.routeTemplate, 'http', duration, result);
  // 旧路由的迟到请求仍按其发起页归类，不可充当新页的首条读取。
  if (visit?.id === read.id && visit.firstRead) {
    visit.firstRead = false;
    add(read.routeTemplate, 'firstRead', performance.now() - visit.start, result);
  }
}
