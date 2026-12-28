import { afterEach, expect, it, vi } from 'vitest';
import { refreshFailedModules, rememberFailedModule } from '../lazyPage';

function failure(path: string, rel = 'modulepreload') {
  const link = document.createElement('link');
  link.rel = rel;
  link.setAttribute('href', path);
  link.addEventListener('error', rememberFailedModule);
  link.dispatchEvent(new Event('error'));
}

afterEach(() => vi.unstubAllGlobals());

it('仅在手动重载时重取同源静态模块，排除业务路径、查询、跨域、凭据及其他类型', async () => {
  const fetch = vi.fn().mockResolvedValue({ ok: true, arrayBuffer: vi.fn() });
  vi.stubGlobal('fetch', fetch);
  const js = '/assets/Test-abc123_X.js';
  for (const path of [
    'https://external.invalid' + js,
    'http://[invalid',
    location.origin.replace('://', '://user@') + js,
    '/api/console/system/health',
    '/assets/../api/Test-abc123_X.js',
    '/assets/test.js',
    '/assets/Test-abc123_X.css',
    js + '?id=private',
    js + '#fragment',
    js,
    location.origin + js,
  ])
    failure(path);
  failure('/assets/Other-ABC_4567.js', 'stylesheet');
  expect(fetch).not.toHaveBeenCalled();
  const { signal } = new AbortController();
  await refreshFailedModules(signal);
  await refreshFailedModules(signal);
  expect(fetch).toHaveBeenCalledTimes(1);
  expect(fetch).toHaveBeenCalledWith(js, {
    cache: 'reload',
    credentials: 'omit',
    mode: 'same-origin',
    redirect: 'error',
    referrerPolicy: 'no-referrer',
    signal,
  });
});

it('只保留四个失败模块，网络异常不会阻止重新获取入口，也不循环重试', async () => {
  const fetch = vi.fn().mockRejectedValue(new TypeError('network'));
  vi.stubGlobal('fetch', fetch);
  for (let i = 0; i < 6; i++) failure('/assets/Test-' + i + 'abcdefg.js');
  await refreshFailedModules(new AbortController().signal);
  expect(fetch.mock.calls.map(([path]) => path)).toEqual(
    [2, 3, 4, 5].map((id) => '/assets/Test-' + id + 'abcdefg.js'),
  );
});
