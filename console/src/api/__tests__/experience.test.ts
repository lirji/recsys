import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { experienceTemplate, knownExperienceTemplate } from '../nav';

const auth = vi.hoisted(() => ({ resolve: vi.fn() }));
const vitals = vi.hoisted(() => ({ onLCP: vi.fn(), onINP: vi.fn(), onCLS: vi.fn() }));
vi.mock('web-vitals', () => vitals);
vi.mock('../../auth/oidc', () => ({ resolveToken: auth.resolve }));
const send = vi.fn();
const token = (tenant = 'team') =>
  'a.' + btoa(JSON.stringify({ sub: 'account', tenant_id: tenant })) + '.b';
const hide = () => window.dispatchEvent(new Event('pagehide'));
const show = () => document.dispatchEvent(new Event('visibilitychange'));
const events = () => JSON.parse(send.mock.calls[0][1].body).events;
const flush = () => new Promise((resolve) => setTimeout(resolve, 0));
async function load(features = 'experience-send,vitals') {
  vi.stubEnv('VITE_CONSOLE_FEATURES', features);
  vi.stubEnv('VITE_CONSOLE_BUILD', 'build-3');
  vi.stubEnv('VITE_EXPERIENCE_SAMPLE_RATE', '1');
  return import('../experience');
}
beforeEach(() => {
  vi.resetModules();
  vi.clearAllMocks();
  auth.resolve.mockResolvedValue(token());
  send.mockResolvedValue({ status: 204 });
  vi.stubGlobal('fetch', send);
});
afterEach(async () => {
  (await import('../../exposure/identity')).revokeExposureSession();
  vi.unstubAllGlobals();
  vi.unstubAllEnvs();
  vi.restoreAllMocks();
});

describe('模板和指标分桶', () => {
  it('模板只来自已登记页面，任何动态实参均不返回', () => {
    expect(experienceTemplate('/advertiser/234002/ads')).toBe('/advertiser/:advId/ads');
    expect(experienceTemplate('/advertiser/ad/124')).toBe('/advertiser/ad/:adId');
    expect(experienceTemplate('/reports/ad-report')).toBe('/reports/:category');
    expect(experienceTemplate('/recommend')).toBe('/recommend');
    for (const p of [
      '/observability',
      '/login',
      '/callback',
      '/reports/ad-report/private',
      '/advertiser/users',
      '/user360?q=private',
      '//host',
      '/advertiser/44/secret',
    ])
      expect(experienceTemplate(p)).toBeUndefined();
    expect(knownExperienceTemplate('/advertiser/13')).toBe(false);
  });
  it('不把零值当无数据，边界单独归桶', async () => {
    const { valueBucket } = await load('');
    expect([0, 100, 500, 1000, 2500, 4000].map((v) => valueBucket('http', v))).toEqual([
      'lt100',
      'lt500',
      'lt1000',
      'lt2500',
      'lt4000',
      'ge4000',
    ]);
    expect([0, 0.1, 0.25].map((v) => valueBucket('CLS', v))).toEqual([
      'clsLow',
      'clsMid',
      'clsHigh',
    ]);
  });
  it('默认仅本地，首个读取每页一次，迟到结果不污染新页，自监测不入样本', async () => {
    const m = await load('');
    m.visitExperience('/recommend', true);
    const old = m.beginExperienceRead();
    m.visitExperience('/advertiser/9', true);
    m.routeReady('/advertiser/9');
    m.routeReady('/advertiser/9');
    m.endExperienceRead(old, 50, 500);
    m.endExperienceRead(m.beginExperienceRead(), 500, 200);
    m.endExperienceRead(m.beginExperienceRead(), 500, 403);
    m.visitExperience('/observability', true);
    m.recordRenderError();
    m.endExperienceRead(m.beginExperienceRead(), 30, 200);
    const rows = m.experienceSnapshot().samples;
    expect(rows.map((s) => s.metric)).toEqual(['http', 'firstRead', 'http', 'http', 'navigation']);
    expect(rows[1].routeTemplate).toBe('/advertiser/:id');
    expect(rows[3]).toMatchObject({ routeTemplate: '/recommend', resultClass: 'server' });
    hide();
    await flush();
    expect(send).not.toHaveBeenCalled();
    expect(vitals.onLCP).not.toHaveBeenCalled();
    expect(auth.resolve).not.toHaveBeenCalled();
  });
  it('摘要只接受同窗口、已知模板、兼容指标、正数且维度唯一', async () => {
    const { parseSummary } = await import('../experienceSummary');
    const row = {
      build: 'b1',
      routeTemplate: '/advertiser/:id',
      metric: 'http',
      resultClass: 'ok',
      valueBucket: 'lt100',
      deviceClass: 'mobile',
      count: 18,
      secret: 'private',
    };
    const summary = { fromMs: 0, toMs: 900000, rows: [row] };
    expect(JSON.stringify(parseSummary(summary, '15m'))).not.toContain('private');
    for (const changes of [
      { routeTemplate: '/advertiser/1' },
      { routeTemplate: '/callback' },
      { valueBucket: 'clsLow' },
      { metric: 'foo' },
      { metric: 'renderError' },
      { resultClass: 'render' },
      { count: 0 },
      { count: 1.1 },
      { build: 'user?id=1' },
      { deviceClass: 'tablet' },
    ])
      expect(() => parseSummary({ ...summary, rows: [{ ...row, ...changes }] }, '15m')).toThrow();
    expect(() => parseSummary(summary, '1h')).toThrow();
    expect(() => parseSummary({ ...summary, rows: [row, row] }, '15m')).toThrow();
    expect(() => parseSummary({ ...summary, rows: Array(501).fill(row) }, '15m')).toThrow();
  });
});

describe('文档生命周期与发送界限', () => {
  it('文档指标仅注册一次，按初始路由归类，清空和身份撤销使后续回调失效', async () => {
    const m = await load();
    m.visitExperience('/reports/ad-report', true);
    m.visitExperience('/reports/ad-report', true);
    m.visitExperience('/recommend', true);
    await vi.waitFor(() => expect(vitals.onINP).toHaveBeenCalledTimes(1));
    const callback = vitals.onLCP.mock.calls[0][0];
    callback({ value: 1200, entries: [{ name: 'private' }] });
    callback({ value: 1300 });
    const samples = m.experienceSnapshot().samples;
    expect(samples).toHaveLength(1);
    expect(samples[0]).toMatchObject({
      routeTemplate: '/reports/:category',
      metric: 'LCP',
      valueBucket: 'lt2500',
    });
    expect(JSON.stringify(samples)).not.toContain('private');
    const before = m.beginExperienceRead();
    m.resetExperience(false, true);
    vitals.onCLS.mock.calls[0][0]({ value: 0.5 });
    m.endExperienceRead(before, 1, 200);
    (await import('../../exposure/identity')).revokeExposureSession();
    m.visitExperience('/overview', true);
    vitals.onINP.mock.calls[0][0]({ value: 40 });
    expect(m.experienceSnapshot().samples).toHaveLength(0);
    expect(vitals.onLCP).toHaveBeenCalledTimes(1);
    hide();
    await flush();
    expect(send).not.toHaveBeenCalled();
  });
  it('限制本地容量与批次字段，重复隐藏不重发，429 不补发', async () => {
    const m = await load('experience-send');
    send.mockResolvedValue({ status: 429 });
    m.visitExperience('/advertiser/ad/9007199254740993', true);
    for (let i = 0; i < 201; i++) m.endExperienceRead(m.beginExperienceRead(), 250, 502);
    expect(m.experienceSnapshot().samples).toHaveLength(200);
    hide();
    hide();
    await flush();
    show();
    hide();
    await flush();
    expect(send).toHaveBeenCalledTimes(1);
    expect(m.experienceSnapshot().transfer).toBe('discarded');
    expect(send.mock.calls[0][0]).toBe('/api/console/experience/batches');
    expect(send.mock.calls[0][1]).toMatchObject({
      credentials: 'omit',
      mode: 'same-origin',
      referrerPolicy: 'no-referrer',
      redirect: 'error',
      keepalive: true,
      headers: { Authorization: 'Bearer ' + token() },
    });
    expect(events()).toHaveLength(20);
    expect(events()[0]).toEqual({
      build: 'build-3',
      deviceClass: 'desktop',
      routeTemplate: '/advertiser/ad/:adId',
      metric: 'http',
      valueBucket: 'lt500',
      resultClass: 'server',
      sampleRate: 1,
    });
  });
  it.each(['pause', 'clear', 'revoke', 'restore'])(
    '发送中 %s 立即取消，晚到 ACK 不更新',
    async (reason) => {
      const m = await load('experience-send');
      let done!: (data: { status: number }) => void;
      send.mockImplementationOnce(
        () =>
          new Promise((resolve) => {
            done = resolve;
          }),
      );
      m.visitExperience('/search', true);
      m.recordRenderError();
      hide();
      await flush();
      expect(send).toHaveBeenCalledTimes(1);
      if (reason === 'revoke') (await import('../../exposure/identity')).revokeExposureSession();
      else if (reason === 'restore')
        window.dispatchEvent(new PageTransitionEvent('pageshow', { persisted: true }));
      else m.resetExperience(reason === 'pause', reason === 'clear');
      expect(send.mock.calls[0][1].signal.aborted).toBe(true);
      done({ status: 200 });
      await flush();
      expect(m.experienceSnapshot().transfer).not.toBe('received');
      expect(m.experienceSnapshot().samples).toHaveLength(reason === 'pause' ? 1 : 0);
    },
  );
  it.each([
    'unauthorized',
    'tenant',
    'login',
    'callback',
    'offline',
    'paused',
    'noscope',
    'revoked',
  ])('不发送 %s 环境的样本', async (reason) => {
    const m = await load('experience-send');
    if (reason === 'noscope') auth.resolve.mockResolvedValue('bad');
    m.visitExperience('/user360', reason !== 'unauthorized');
    m.recordRenderError();
    if (reason === 'tenant') auth.resolve.mockResolvedValue(token('other'));
    if (reason === 'login' || reason === 'callback') m.visitExperience('/' + reason, true);
    if (reason === 'paused') m.resetExperience(true, false);
    if (reason === 'offline') vi.spyOn(navigator, 'onLine', 'get').mockReturnValue(false);
    hide();
    if (reason === 'revoked') m.visitExperience('/login', false);
    await flush();
    expect(send).not.toHaveBeenCalled();
  });
});
it.each([401, 403])('接收端返回 %i 即停发，清空、恢复或有新样本也不可重新上传', async (status) => {
  const m = await load('experience-send');
  send.mockResolvedValue({ status });
  m.visitExperience('/search', true);
  m.recordRenderError();
  hide();
  await flush();
  expect(m.experienceSnapshot().transfer).toBe('denied');
  show();
  m.resetExperience(true, true);
  m.resetExperience(false, false);
  m.visitExperience('/recommend', true);
  m.endExperienceRead(m.beginExperienceRead(), 200, 200);
  hide();
  await flush();
  expect(m.experienceSnapshot().transfer).toBe('denied');
  expect(m.experienceSnapshot().samples).toHaveLength(2);
  expect(send).toHaveBeenCalledTimes(1);
});
