import { useEffect, useState, useSyncExternalStore } from 'react';
import { useAuth } from './useAuth';
import { resolveToken } from '../auth/oidc';
import { exposureAuthScope, exposureEpoch, onExposureRevoked } from '../exposure/identity';
import type { ExposureIdentity } from '../api/exposure';

/** 报表仅借用纯身份作用域，不绑定曝光/转化队列或浏览器持久化业务意图。 */
export function useAdvertiserReportIdentity() {
  const { user, ready, switching } = useAuth();
  const epoch = useSyncExternalStore(onExposureRevoked, exposureEpoch);
  const [resolved, setResolved] = useState<{
    identity: ExposureIdentity | null;
    epoch: number;
    user: typeof user;
  } | null>(null);
  const [attempt, setAttempt] = useState(0);
  const allowed =
    ready && !switching && !!user?.roles.some((role) => role === 'ADMIN' || role === 'ADVERTISER');
  useEffect(() => {
    let disposed = false;
    if (!allowed) {
      setResolved(null);
      return;
    }
    void resolveToken()
      .then((token) => {
        if (disposed || epoch !== exposureEpoch()) return;
        const scope = exposureAuthScope(token);
        setResolved({ identity: scope ? { scope, epoch } : null, user, epoch });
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
