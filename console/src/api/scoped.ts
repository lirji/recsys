import { CanceledError } from 'axios';
import { http } from './client';
import { ClientError } from './errors';
import { exposureRequestOptions, type ExposureIdentity } from './exposure';
import { resolveToken } from '../auth/oidc';
import { exposureAuthScope, exposureEpoch } from '../exposure/identity';

/** 操作只归属发起时的身份，token 续期允许同主体，切换组织或会话即失效。 */
export async function resolveIdentity(epoch = exposureEpoch()): Promise<ExposureIdentity> {
  const scope = exposureAuthScope(await resolveToken());
  if (epoch !== exposureEpoch()) throw new CanceledError();
  if (!scope) throw new ClientError('UNAUTHORIZED');
  return { scope, epoch };
}

export async function assertIdentity(identity: ExposureIdentity, signal?: AbortSignal) {
  const token = await resolveToken();
  if (
    signal?.aborted ||
    exposureEpoch() !== identity.epoch ||
    exposureAuthScope(token) !== identity.scope
  )
    throw new CanceledError('身份已变化，原操作失效');
}

export async function scopedGet(
  path: string,
  identity: ExposureIdentity,
  signal?: AbortSignal,
  params?: Record<string, string | number | undefined>,
): Promise<unknown> {
  const response = await http.get<unknown>(path, {
    ...exposureRequestOptions(identity, signal),
    headers: { 'Cache-Control': 'no-store' },
    params,
  });
  await assertIdentity(identity, signal);
  if (response.status !== 200) throw new ClientError('BAD_GATEWAY');
  return response.data;
}
