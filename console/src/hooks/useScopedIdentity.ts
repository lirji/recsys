import { useEffect, useState, useSyncExternalStore } from 'react';
import { useAuth } from './useAuth';
import { resolveIdentity } from '../api/scoped';
import { exposureEpoch, onExposureRevoked } from '../exposure/identity';
import type { ExposureIdentity } from '../api/exposure';

// 管理功能只接受管理员；广告管理同时接受广告主，业务资源仍由服务端二次授权。
export function useScopedIdentity(role: 'ADMIN' | 'ADVERTISER' = 'ADMIN', enabled = true) {
  const { user, ready, switching } = useAuth();
  const epoch = useSyncExternalStore(onExposureRevoked, exposureEpoch);
  const [resolved, setResolved] = useState<{
    identity: ExposureIdentity | null;
    epoch: number;
    user: typeof user;
  } | null>(null);
  const [attempt, setAttempt] = useState(0);
  const allowed =
    enabled && ready && !switching && !!user?.roles.some((r) => r === 'ADMIN' || r === role);
  useEffect(() => {
    let disposed = false;
    if (!allowed) {
      setResolved(null);
      return;
    }
    void resolveIdentity(epoch)
      .then((identity) => {
        if (!disposed && epoch === exposureEpoch()) setResolved({ identity, user, epoch });
      })
      .catch(() => {
        if (!disposed && epoch === exposureEpoch()) setResolved({ identity: null, user, epoch });
      });
    return () => {
      disposed = true;
    };
  }, [allowed, user, epoch, attempt]);
  const current =
    allowed && resolved?.user === user && resolved.epoch === epoch ? resolved : undefined;
  return {
    identity: current?.identity ?? null,
    failed: current?.identity === null,
    retry: () => {
      setResolved(null);
      setAttempt((v) => v + 1);
    },
  };
}
