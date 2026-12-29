import { useEffect, useRef } from 'react';
import type { Delivery } from '../api/personal';

/** 真实内容卡片连续达到原测量政策才可见。移出、失焦、覆盖和 BFCache 冻结都从零重新计时。 */
export function usePersonalVisibility(view: Delivery, enabled: boolean, visible: () => void) {
  const ref = useRef<HTMLElement>(null);
  const latest = useRef(visible);
  latest.current = visible;
  useEffect(() => {
    const target = ref.current;
    const { expiresAt, minDurationMs, minRatioBps } = view;
    if (
      !target ||
      !enabled ||
      !expiresAt ||
      !view.measurable ||
      typeof IntersectionObserver === 'undefined'
    )
      return;
    const threshold = minRatioBps / 10000;
    let start: number | null = null,
      done = false,
      hidden = false;
    let timer: ReturnType<typeof setTimeout> | undefined;
    function reset() {
      start = null;
      clearTimeout(timer);
    }
    function eligible() {
      return !hidden && !done && !document.hidden && document.hasFocus() && Date.now() < expiresAt!;
    }
    function tick() {
      if (!eligible() || start === null || !target?.isConnected) return reset();
      const pending = watch.takeRecords();
      if (pending.length) {
        sample(pending);
        return;
      }
      const left = minDurationMs - (performance.now() - start);
      if (left > 0) {
        timer = setTimeout(tick, Math.ceil(left));
        return;
      }
      done = true;
      watch.disconnect();
      latest.current();
    }
    function sample(entries: IntersectionObserverEntry[]) {
      for (const row of entries) {
        if (!row.isIntersecting || row.intersectionRatio < threshold || !eligible()) {
          reset();
          continue;
        }
        if (start === null) {
          start = performance.now();
          timer = setTimeout(tick, minDurationMs);
        }
      }
    }
    const watch = new IntersectionObserver(sample, { threshold: [0, threshold, 1] });
    function restart() {
      reset();
      watch.disconnect();
      watch.takeRecords();
      if (eligible() && target) watch.observe(target);
    }
    function pause() {
      hidden = true;
      restart();
    }
    function resume() {
      hidden = false;
      restart();
    }
    window.addEventListener('pagehide', pause);
    window.addEventListener('pageshow', resume);
    window.addEventListener('blur', pause);
    window.addEventListener('focus', resume);
    document.addEventListener('visibilitychange', restart);
    restart();
    return () => {
      done = true;
      watch.disconnect();
      reset();
      window.removeEventListener('pagehide', pause);
      window.removeEventListener('pageshow', resume);
      window.removeEventListener('blur', pause);
      window.removeEventListener('focus', resume);
      document.removeEventListener('visibilitychange', restart);
    };
  }, [view, enabled]);
  return ref;
}
