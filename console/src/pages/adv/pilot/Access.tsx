import { useState, type ReactNode } from 'react';
import { useQuery } from '@tanstack/react-query';
import { Alert, Button } from 'antd';
import { Link } from 'react-router-dom';
import ScopedPanel from '../../../components/ScopedPanel';
import { features } from '../../../config/features';
import { access, base, id, labels, type Area, type Scope } from '../../../api/pilot';
import { scopedGet } from '../../../api/scoped';
import type { ExposureIdentity } from '../../../api/exposure';
import { Loading } from './common';

type Gate = { owner: string; area?: Area; children?: (s: Scope) => ReactNode };
export default function Access(props: Gate) {
  if (props.area ? !features[props.area] : !Object.keys(labels).some((k) => features[k as Area]))
    return props.area ? <Alert type="info" message="此操作模块未启用" /> : null;
  try {
    id(props.owner);
  } catch {
    return <Alert type="error" message="广告主编号无效" />;
  }
  return (
    <ScopedPanel role="ADVERTISER">
      {(identity) => (
        <Boundary
          key={[identity.epoch, props.owner, props.area].join('/')}
          {...props}
          identity={identity}
        />
      )}
    </ScopedPanel>
  );
}
function Boundary({ owner, area, children, identity }: Gate & { identity: ExposureIdentity }) {
  const [blocked, setBlocked] = useState(false);
  const q = useQuery({
    queryKey: ['pilot-access', identity.epoch, owner, area],
    queryFn: async ({ signal }) =>
      access(await scopedGet(base(owner) + '/operation-access', identity, signal), owner),
    retry: false,
    gcTime: 0,
    staleTime: 0,
    refetchOnWindowFocus: 'always',
  });
  if (blocked || q.isError || (area && q.data && !q.data.view[area]))
    return area ? (
      <Alert
        type="warning"
        message="无法确认当前广告主的操作权限"
        action={
          <Button
            onClick={() => {
              setBlocked(false);
              void q.refetch();
            }}
          >
            重新核对
          </Button>
        }
      />
    ) : null;
  if (!q.data || q.isFetching) return area ? <Loading q={q} /> : null;
  const permissions = q.data;
  if (area) return children?.({ identity, owner, permissions, revoked: () => setBlocked(true) });
  const links = (Object.keys(labels) as Area[]).filter((k) => permissions.view[k]);
  return links.length ? (
    <nav className="catalog-links" aria-label="隔离操作">
      <strong>隔离操作</strong>
      {links.map((a) => (
        <Link key={a} to={'/advertiser/' + owner + '/' + a}>
          {labels[a]}
        </Link>
      ))}
    </nav>
  ) : null;
}
