import { CanceledError } from 'axios';
import { features } from '../config/features';
import { exposureEpoch, onExposureRevoked } from '../exposure/identity';
import { http } from './client';
import { identifier, object, oneOf, requireData, validCommandId } from './contract';
import { ClientError, toApiError } from './errors';
import { exposureRequestOptions, type ExposureIdentity } from './exposure';
import {
  checkJobReceipt,
  jobPath,
  jobReceipt,
  sha,
  validateJobIntent,
  type JobAction,
} from './jobs';
import { assertIdentity, scopedGet } from './scoped';

export type CommandResource =
  | { kind: 'experiment' }
  | { kind: 'incident'; id: string }
  | { kind: 'job'; id: string; control?: boolean };
export type VersionReceipt = {
  id: string;
  state: 'SENDING' | 'PENDING' | 'COMPLETED' | 'REJECTED' | 'UNCERTAIN' | 'CONFLICT' | 'PAUSED';
  jobAction?: JobAction;
  resultRef?: string;
  version?: string;
  expectedVersion?: string;
  slot?: string;
};

function endpoint(resource: CommandResource) {
  if (resource.kind === 'job')
    return jobPath + '#' + sha(resource.id) + (resource.control ? '/control' : '');
  if (resource.kind === 'experiment') return '/api/experiment/commands';
  return `/api/console/incidents/${encodeURIComponent(identifier(resource.id))}/actions`;
}

const storage = 'recsys.ops.pending.v1';
const receipts = new Map<string, VersionReceipt>();
const listeners = new Set<() => void>();
export function lastCommand(resource: CommandResource) {
  return receipts.get(endpoint(resource));
}
export function isOutstanding(receipt?: VersionReceipt) {
  return !!receipt && ['SENDING', 'PENDING', 'UNCERTAIN'].includes(receipt.state);
}
export function onCommandUpdate(listener: () => void) {
  listeners.add(listener);
  return () => {
    listeners.delete(listener);
  };
}
function notify() {
  listeners.forEach((listener) => listener());
}
onExposureRevoked(() => {
  receipts.clear();
  try {
    sessionStorage.removeItem(storage);
  } catch {
    /* 存储不可用仍清除内存 */
  }
  notify();
});

// 仅在当前标签保留未决号。组织、主体、对象和控制通道共同决定槽位，不落令牌或表单。
async function pendingSlot(identity: ExposureIdentity, path: string) {
  const bytes = new TextEncoder().encode(JSON.stringify([identity.scope, path]));
  const digest = await crypto.subtle.digest('SHA-256', bytes);
  if (identity.epoch !== exposureEpoch()) throw new CanceledError();
  return Array.from(new Uint8Array(digest)).join('-');
}
function pendingEntries() {
  const entries = object(JSON.parse(sessionStorage.getItem(storage) ?? '{}'));
  requireData(Object.keys(entries).length <= 64);
  return entries;
}
export async function restoreCommand(identity: ExposureIdentity, resource: CommandResource) {
  const path = endpoint(resource);
  const slot = await pendingSlot(identity, path);
  const id = pendingEntries()[slot];
  if (id != null) {
    requireData(validCommandId(id));
    if (!receipts.has(path)) setReceipt(path, { id, state: 'UNCERTAIN', slot });
  }
  return true;
}

// 只保存原编号、状态和版本，不保留草稿、动作原因或操作者。未决操作不被较新的结果挤掉。
function setReceipt(path: string, result: VersionReceipt) {
  if (!receipts.has(path) && receipts.size >= 64) {
    const settled = [...receipts].find(([, value]) => !isOutstanding(value));
    if (!settled) throw new ClientError('CONFLICT');
    receipts.delete(settled[0]);
  }
  const slot = result.slot;
  if (slot) {
    try {
      const entries = pendingEntries();
      if (result.state === 'SENDING') {
        if (entries[slot] || Object.keys(entries).length >= 64) throw new ClientError('CONFLICT');
        entries[slot] = result.id;
      } else if (!isOutstanding(result) && entries[slot] === result.id) delete entries[slot];
      sessionStorage.setItem(storage, JSON.stringify(entries));
    } catch {
      if (result.state === 'SENDING') throw new ClientError('SERVICE_UNAVAILABLE');
      // 已发出时保留内存回执，不能把存储故障误报成服务端拒绝。
    }
  }
  receipts.set(path, result);
  notify();
  return result;
}

function parseResult(value: unknown, resource: CommandResource, id: string): VersionReceipt {
  if (resource.kind === 'job') {
    const r = jobReceipt(value);
    requireData(
      r.commandId === id &&
        r.resourceId === resource.id &&
        Boolean(resource.control) === (r.action === 'CANCEL'),
    );
    const state =
      r.state === 'SUCCEEDED'
        ? 'COMPLETED'
        : r.state === 'ACCEPTED' || r.state === 'RUNNING'
          ? 'PENDING'
          : r.state;
    return {
      id,
      state,
      version: r.version,
      jobAction: r.action,
      resultRef: r.resultRef ?? undefined,
    };
  }
  const row = object(value);
  requireData(
    row.commandId === id && (resource.kind !== 'incident' || row.incidentId === resource.id),
  );
  return {
    id,
    state: oneOf(row.state, ['PENDING', 'COMPLETED', 'REJECTED']),
    version: identifier(row.version),
  };
}

export async function queryVersionCommand(
  identity: ExposureIdentity,
  resource: CommandResource,
  id: string,
  signal: AbortSignal,
) {
  const enabled =
    resource.kind === 'job'
      ? features.jobRuns
      : resource.kind === 'experiment'
        ? features.experimentVersions
        : features.incidents;
  if (!enabled) throw new ClientError('FORBIDDEN');
  if (!validCommandId(id)) throw new ClientError('BAD_REQUEST');
  const path = endpoint(resource);
  const previous = receipts.get(path);
  const result = parseResult(
    resource.kind === 'job'
      ? await checkJobReceipt(identity, id, signal)
      : await scopedGet(path + '/' + id, identity, signal),
    resource,
    id,
  );
  if (previous?.id === id && previous.jobAction)
    requireData(previous.jobAction === result.jobAction);
  if (resource.kind !== 'job' && previous?.id === id && result.state === 'COMPLETED')
    requireData(previous.expectedVersion !== result.version);
  if (
    previous?.id === id &&
    (previous.state === 'COMPLETED' || previous.state === 'REJECTED' || previous.state === 'PAUSED')
  )
    requireData(
      result.state === previous.state && (!previous.version || result.version === previous.version),
    );
  // 查历史编号只显示这一条；迟到的历史记录不得覆盖新提交，也不能让终态回退到处理中。
  if (
    previous === receipts.get(path) &&
    previous?.id === id &&
    isOutstanding(previous) &&
    previous.state !== 'SENDING'
  )
    setReceipt(path, { ...result, slot: previous.slot, expectedVersion: previous.expectedVersion });
  return result;
}

export async function submitVersionCommand(
  identity: ExposureIdentity,
  resource: CommandResource,
  body: {
    expectedVersion: string;
    action: string;
    changes?: unknown;
    targetVersion?: string;
    assigneeId?: string;
  },
) {
  const enabled =
    resource.kind === 'job'
      ? features.jobCommands
      : resource.kind === 'experiment'
        ? features.experimentCommands
        : features.incidentActions;
  if (!enabled) throw new ClientError('FORBIDDEN');
  const path = endpoint(resource);
  if (resource.kind === 'incident') {
    identifier(body.expectedVersion);
    oneOf(body.action, ['CLAIM', 'TRANSFER', 'RESOLVE']);
    requireData(body.changes === undefined && body.targetVersion === undefined);
    if (body.action === 'TRANSFER') identifier(body.assigneeId);
    else requireData(body.assigneeId === undefined);
  }
  let jobAction: JobAction | undefined;
  if (resource.kind === 'job') {
    jobAction = oneOf(body.action, ['VALIDATE', 'RUN', 'RESUME', 'CANCEL']);
    requireData((jobAction === 'CANCEL') === Boolean(resource.control));
    requireData(body.assigneeId === undefined && body.targetVersion === undefined);
    validateJobIntent(resource.id, jobAction, body.expectedVersion, body.changes);
  }
  const slot =
    features.quality && resource.kind !== 'experiment'
      ? await pendingSlot(identity, path)
      : undefined;
  if (isOutstanding(receipts.get(path))) throw new ClientError('CONFLICT');
  if (!globalThis.crypto?.randomUUID || typeof globalThis.structuredClone !== 'function')
    throw new ClientError('SERVICE_UNAVAILABLE');
  if (identity.epoch !== exposureEpoch()) throw new CanceledError();
  const id = crypto.randomUUID();
  const data = { ...structuredClone(body), commandId: id };
  const save = (receipt: VersionReceipt) =>
    setReceipt(path, {
      ...receipt,
      slot,
      ...(jobAction ? { jobAction } : {}),
      expectedVersion: body.expectedVersion,
    });
  save({ id, state: 'SENDING' });
  try {
    const response =
      resource.kind === 'job'
        ? await http.put<unknown>(
            jobPath + '/' + id,
            { ...object(data.changes), action: data.action, expectedVersion: data.expectedVersion },
            exposureRequestOptions(identity),
          )
        : await http.post<unknown>(path, data, exposureRequestOptions(identity));
    await assertIdentity(identity);
    const result = parseResult(response.data, resource, id);
    if (resource.kind === 'job') {
      requireData(
        result.jobAction === jobAction &&
          response.status === (result.state === 'PENDING' ? 202 : 200),
      );
    } else requireData(result.state !== 'COMPLETED' || result.version !== body.expectedVersion);
    return save(result);
  } catch (error) {
    if (identity.epoch !== exposureEpoch()) throw new CanceledError();
    const { status } = toApiError(error);
    if (status === 409) return save({ id, state: 'CONFLICT' });
    if (status === 400 || status === 403 || status === 404) {
      save({ id, state: 'REJECTED' });
      throw error;
    }
    return save({ id, state: 'UNCERTAIN' });
  }
}
