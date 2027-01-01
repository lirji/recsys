import { useLayoutEffect, useRef, type MouseEvent } from 'react';
import { useLocation } from 'react-router-dom';
import { onExposureRevoked } from '../../exposure/identity';

type Destination = { pathname: string; target: string; id: string };
const destinations = new Map<string, Destination>();
onExposureRevoked(() => destinations.clear());

/** 以来源历史条目区分同名对象和多级下钻。新文档、换用户或直接访问使用站内固定入口。 */
export function useCatalogOrigin(ready: boolean) {
  const location = useLocation();
  const root = useRef<HTMLDivElement>(null);
  const entry = destinations.get(location.state?.catalogKey);
  const source = entry?.target.split('?')[0] === location.pathname ? entry.pathname : undefined;
  const origin = (id: string) => ({
    state: { catalogKey: location.key },
    onClick: (event: MouseEvent<HTMLAnchorElement>) => {
      if (event.button !== 0 || event.metaKey || event.ctrlKey || event.shiftKey || event.altKey)
        return;
      destinations.set(location.key, {
        pathname: location.pathname,
        target: event.currentTarget.pathname + event.currentTarget.search,
        id,
      });
      if (destinations.size > 32) destinations.delete(destinations.keys().next().value!);
    },
  });

  useLayoutEffect(() => {
    if (!ready || !root.current) return;
    const saved = destinations.get(location.key);
    if (!saved || saved.pathname !== location.pathname) return;
    const links = Array.from(root.current.querySelectorAll('a'));
    const exact = links.find(
      (a) =>
        a.getClientRects().length > 0 &&
        a.pathname + a.search === saved.target &&
        (a.closest('[data-row-key]')?.getAttribute('data-row-key') ?? saved.id) === saved.id,
    );
    const node = exact ?? root.current.querySelector('input') ?? links[0];
    if (!node) return;
    destinations.delete(location.key);
    node.focus({ preventScroll: true });
    node.scrollIntoView?.({ block: 'center', inline: 'nearest' });
  }, [ready, location.key, location.pathname]);
  return { root, origin, source };
}
