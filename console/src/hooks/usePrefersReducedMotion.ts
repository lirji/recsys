import { useSyncExternalStore } from 'react';

const query = '(prefers-reduced-motion: reduce)';
function subscribe(onChange: () => void) {
  const media = window.matchMedia?.(query);
  media?.addEventListener?.('change', onChange);
  return () => media?.removeEventListener?.('change', onChange);
}
const matches = () => window.matchMedia?.(query).matches ?? false;

/** 首次构造图表即遵守系统设置，运行时切换也同步到画布和漏斗动画。 */
export function usePrefersReducedMotion() {
  return useSyncExternalStore(subscribe, matches, () => true);
}
