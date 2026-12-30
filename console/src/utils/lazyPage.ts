import { lazy, type ComponentType } from 'react';

export class PageLoadError extends Error {}

// React 会复用被拒绝的模块 Promise。区分加载和渲染失败，避免局部重试始终命中同一次失败。
export function lazyPage<P extends object>(load: () => Promise<{ default: ComponentType<P> }>) {
  return lazy(async () => {
    try {
      return await load();
    } catch {
      throw new PageLoadError();
    }
  });
}

const failedModules = new Set<string>();

/** WebKit 可能跨刷新复用失败的 modulepreload。只记本构建格式的同源静态路径。 */
export function rememberFailedModule(event: Event) {
  const target = event.target;
  if (!(target instanceof HTMLLinkElement) || target.rel !== 'modulepreload') return;
  const path = target.getAttribute('href');
  if (!path) return;
  let asset: URL;
  try {
    asset = new URL(path, document.baseURI);
  } catch {
    return;
  }
  if (
    asset.origin !== window.location.origin ||
    asset.username ||
    asset.password ||
    asset.search ||
    asset.hash ||
    !/^\/assets\/[A-Za-z0-9_-]+-[A-Za-z0-9_-]{8}\.js$/.test(asset.pathname)
  )
    return;
  failedModules.add(asset.pathname);
  if (failedModules.size > 4) failedModules.delete(Array.from(failedModules)[0]);
}

/** 仅手动重载触发。请求失败也需重新取得入口 HTML，以应对服务端已切换构建的情况。 */
export async function refreshFailedModules(signal: AbortSignal) {
  const paths = [...failedModules];
  failedModules.clear();
  await Promise.allSettled(
    paths.map(async (path) => {
      const response = await fetch(path, {
        cache: 'reload',
        credentials: 'omit',
        referrerPolicy: 'no-referrer',
        mode: 'same-origin',
        redirect: 'error',
        signal,
      });
      if (response.ok) await response.arrayBuffer();
    }),
  );
}
