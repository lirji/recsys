import { CanceledError, type AxiosRequestConfig } from 'axios';
import { features } from '../config/features';
import { exposureEpoch, onExposureRevoked } from '../exposure/identity';
import { advertiserId } from './advertiserIds';
import type { CatalogCommand } from './catalogCommands';
import { http } from './client';
import { ClientError, toApiError } from './errors';
import { exposureRequestOptions } from './exposure';
import { assertIdentity, resolveIdentity, scopedGet } from './scoped';

const commandHeader = 'X-Catalog-Command-Id';
const ownerHeader = 'X-Catalog-Advertiser-Id';
type Receipt = {
  owner?: string;
  action: string;
  id: string;
  state: 'sending' | 'unknown' | 'confirmed' | 'refused';
};

const pending = new Map<string | undefined, symbol>();
let receipts: readonly Receipt[] = [];
const listeners = new Set<() => void>();
export const recentCatalogWrites = () => receipts;
export function subscribeCatalogWrites(listener: () => void) {
  listeners.add(listener);
  return () => {
    listeners.delete(listener);
  };
}
function publish(rows: readonly Receipt[]) {
  let settled = 0;
  receipts = rows.filter((r) => r.state === 'sending' || r.state === 'unknown' || ++settled <= 24);
  listeners.forEach((listener) => listener());
}
onExposureRevoked(() => {
  pending.clear();
  publish([]);
});

function finish(id: string, state: Receipt['state']) {
  publish(receipts.map((row) => (row.id === id ? { ...row, state } : row)));
}

/** 仅手工核对原号的终态解除未决锁。开户命令的返回值可能已带新广告主 ID。 */
export function acknowledgeCatalog(owner: string | undefined, result: CatalogCommand) {
  const receipt = receipts.find((row) => row.owner === owner && row.id === result.commandId);
  if (receipt?.state !== 'unknown' || (owner && result.advertiserId !== owner)) return;
  if (result.state === 'REJECTED') finish(receipt.id, 'refused');
  if (result.state === 'COMPLETED' && result.hasResult) finish(receipt.id, 'confirmed');
}

interface Write<T, R> {
  action: string;
  path: string;
  method: 'post' | 'put' | 'delete';
  owner: string | undefined | null;
  body?: unknown;
  params?: Record<string, string | undefined>;
  decode: (wire: T) => R;
}

function dispatch<T, R>(job: Write<T, R>, config?: AxiosRequestConfig) {
  const { method, path, body, params } = job;
  const options = params ? { ...config, params } : config;
  if (method === 'delete') return options ? http.delete<T>(path, options) : http.delete<T>(path);
  if (options) return http[method]<T>(path, body, options);
  return body === undefined ? http[method]<T>(path) : http[method]<T>(path, body);
}

export async function catalogWrite<T, R>(job: Write<T, R>): Promise<R> {
  if (!features.catalogCommands) return job.decode((await dispatch(job)).data);
  if (!features.catalogWrites || typeof globalThis.structuredClone !== 'function')
    throw new ClientError('CATALOG_NOT_READY');
  const owner = job.owner === null ? undefined : advertiserId(job.owner);
  if (pending.has(owner)) throw new ClientError('CATALOG_CONFLICT');
  if (receipts.some((row) => row.owner === owner && row.state === 'unknown'))
    throw new ClientError('CATALOG_RESULT_UNKNOWN');
  if (receipts.filter((r) => r.state === 'unknown').length + pending.size >= 32)
    throw new ClientError('CATALOG_NOT_READY');

  // 从准入检查到回显校验全程独占；请求快照只在该调用栈保留。
  const operation = Symbol();
  const snapshot = { ...job, body: structuredClone(job.body), params: { ...job.params } };
  pending.set(owner, operation);
  try {
    const identity = await resolveIdentity();
    const capability = await scopedGet('/api/advertiser/catalog-capabilities', identity);
    if (
      !capability ||
      typeof capability !== 'object' ||
      !('reliable' in capability && capability.reliable === true) ||
      !('admission' in capability && capability.admission === true) ||
      !('strictHeaders' in capability && capability.strictHeaders === true) ||
      !globalThis.crypto?.randomUUID
    )
      throw new ClientError('CATALOG_NOT_READY');
    if (exposureEpoch() !== identity.epoch) throw new CanceledError();
    const id = crypto.randomUUID();
    const headers = { [commandHeader]: id, ...(owner ? { [ownerHeader]: owner } : {}) };
    publish([{ id, owner, action: job.action, state: 'sending' }, ...receipts]);
    try {
      const response = await dispatch(snapshot, {
        ...exposureRequestOptions(identity),
        timeout: 20_000,
        headers,
      });
      await assertIdentity(identity);
      const echoedId = response.headers[commandHeader.toLowerCase()];
      const echoedOwner = response.headers[ownerHeader.toLowerCase()];
      if (echoedId !== id || (owner && echoedOwner != null && echoedOwner !== owner))
        throw new ClientError('CATALOG_RESULT_UNKNOWN');
      if (
        job.method === 'delete' &&
        (!response.data ||
          typeof response.data !== 'object' ||
          !('ok' in response.data && response.data.ok === true))
      )
        throw new ClientError('CATALOG_RESULT_UNKNOWN');
      const result = job.decode(response.data);
      if (
        !owner &&
        echoedOwner != null &&
        echoedOwner !== (result as { advertiserId: string }).advertiserId
      )
        throw new ClientError('CATALOG_RESULT_UNKNOWN');
      finish(id, 'confirmed');
      return result;
    } catch (error) {
      if (exposureEpoch() !== identity.epoch) throw new CanceledError();
      const { status, code } = toApiError(error);
      if (
        status === 400 ||
        status === 403 ||
        status === 404 ||
        status === 409 ||
        code === 'CATALOG_NOT_READY'
      ) {
        finish(id, 'refused');
        throw error;
      }
      finish(id, 'unknown');
      throw new ClientError('CATALOG_RESULT_UNKNOWN');
    }
  } finally {
    if (pending.get(owner) === operation) pending.delete(owner);
  }
}
