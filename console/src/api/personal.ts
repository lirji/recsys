import { CanceledError } from 'axios';
import { resolveToken } from '../auth/oidc';
import { exposureEpoch, personalScope } from '../exposure/identity';
import { http } from './client';
import {
  array,
  bool,
  cursor,
  distinct,
  integer,
  object,
  oneOf,
  requireData,
  text,
  timestamp,
  validCommandId,
} from './contract';
import { exposureRequestOptions, type ExposureIdentity } from './exposure';
import { resolveIdentity } from './scoped';
import { toApiError } from './errors';

export interface Pilot extends ExposureIdentity {
  binding: string;
  storage: string;
}
export async function resolvePilot(): Promise<Pilot> {
  const identity = await resolveIdentity();
  const binding = personalScope(await resolveToken());
  if (!binding || identity.epoch !== exposureEpoch()) throw new CanceledError();
  const hash = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(binding));
  const storage = Array.from(new Uint8Array(hash), (v) => v.toString(16).padStart(2, '0')).join('');
  return { ...identity, binding, storage };
}

export const uuid = (value: unknown) => {
  requireData(validCommandId(value) && value === value.toLowerCase());
  return value;
};
export function decimal(value: unknown, zero = false) {
  const v = text(value, 19);
  requireData(
    (/^[1-9][0-9]*$/.test(v) || (zero && v === '0')) && BigInt(v) <= 9223372036854775807n,
  );
  return v;
}
const optionalId = (v: unknown) => (v == null ? null : uuid(v));
const optionalTime = (v: unknown) => (v == null ? null : timestamp(v));

export const feedbackLabels = {
  NOT_INTERESTED: '不感兴趣',
  LESS_CATEGORY: '减少这类内容',
  BLOCK_ITEM: '屏蔽这条内容',
} as const;
export type FeedbackKind = keyof typeof feedbackLabels;
export type PreferenceInput =
  | { kind: 'REVOKE'; expectedVersion: string; ruleId: string }
  | {
      kind: FeedbackKind;
      expectedVersion: string;
      deliveryId: string;
      itemId: string;
    };
export type DeliveryInput =
  | { scene: 'FEED'; size: number; sessionRef?: string }
  | {
      scene: 'SEARCH';
      size: number;
      query?: string;
      imageRef?: string;
      sessionRef?: string;
    };
export type SessionInput = { action: 'OPEN' } | { action: 'CLOSE'; sessionRef: string };
export interface Signal {
  sessionRef: string;
  seq: number;
  deliveryId: string;
  itemId: string;
  kind: 'CLICK' | 'DWELL' | 'PLAY';
  occurredAt: number;
  durationMs: number;
  visible: true;
  focused: true;
}
interface ReceiptTarget {
  receiptRef: string;
  exposureId: string;
  policyVersion: string;
}
export type ReceiptInput = ReceiptTarget &
  (
    | { kind: 'CLICK' }
    | { kind: 'VISIBLE'; minRatioBps: number; durationMs: number; visible: true; focused: true }
  );

export function parseDelivery(value: unknown, id: string) {
  const v = object(value);
  requireData(uuid(v.operationId) === id);
  const state = oneOf(v.state, ['COMPLETE', 'PENDING', 'PAUSED']);
  const policyVersion = text(v.policyVersion, 64);
  requireData(/^[A-Za-z0-9_.-]+$/.test(policyVersion));
  const issuedAt = optionalTime(v.issuedAt),
    expiresAt = optionalTime(v.expiresAt);
  const measurable = bool(v.measurable);
  if (state === 'COMPLETE')
    requireData(
      issuedAt !== null &&
        expiresAt !== null &&
        expiresAt > issuedAt &&
        expiresAt - issuedAt <= 86400000,
    );
  else requireData(!measurable && expiresAt === null && issuedAt === null);
  const items = array(v.items, 50).map((value) => {
    const i = object(value);
    const receiptRef = optionalId(i.receiptRef);
    requireData(measurable === (receiptRef !== null));
    const description = i.description ?? '';
    requireData(typeof description === 'string' && description.length <= 16000);
    return {
      itemId: decimal(i.itemId),
      title: text(i.title, 2000),
      category: i.category == null ? null : text(i.category, 200),
      description,
      position: integer(i.position, 1, 50),
      reasonRef: optionalId(i.reasonRef),
      receiptRef,
      exposureId: uuid(i.exposureId),
    };
  });
  distinct(items, (i) => i.itemId);
  distinct(items, (i) => i.exposureId);
  if (measurable) distinct(items, (i) => i.receiptRef!);
  requireData(
    (state === 'COMPLETE' || !items.length) &&
      items.every((x, i) => !i || x.position > items[i - 1].position),
  );
  return {
    operationId: id,
    deliveryId: uuid(v.deliveryId),
    policyVersion,
    minRatioBps: integer(v.minRatioBps, 1, 10000),
    minDurationMs: integer(v.minDurationMs, 1, 300000),
    issuedAt,
    expiresAt,
    measurable,
    state,
    degraded: bool(v.degraded),
    items,
  };
}
export type Delivery = ReturnType<typeof parseDelivery>;
export type CardItem = Delivery['items'][number];

export function parsePreferences(value: unknown) {
  const v = object(value),
    revision = decimal(v.revision, true);
  const items = array(v.items, 30).map((row) => {
    const r = object(row);
    const kind = oneOf(r.kind, ['BLOCK_ITEM', 'LESS_CATEGORY', 'NOT_INTERESTED']);
    const targetType = oneOf(r.targetType, ['ITEM', 'CATEGORY']);
    const ruleId = uuid(r.ruleId),
      version = decimal(r.version);
    requireData(
      (kind === 'LESS_CATEGORY') === (targetType === 'CATEGORY') &&
        BigInt(version) <= BigInt(revision),
    );
    return {
      kind,
      targetType,
      target: targetType === 'ITEM' ? decimal(r.target) : text(r.target, 256),
      ruleId,
      version,
      expiresAt: optionalTime(r.expiresAt),
    };
  });
  return {
    revision,
    writable: bool(v.writable),
    sessions: bool(v.sessions),
    items: distinct(items, (i) => i.ruleId),
    nextCursor: cursor(v.nextCursor),
  };
}
export type Preferences = ReturnType<typeof parsePreferences>;

export function parseReceipt(value: unknown, id: string, input: ReceiptInput) {
  const v = object(value);
  requireData(
    uuid(v.commandId) === id &&
      uuid(v.exposureId) === input.exposureId &&
      v.policyVersion === input.policyVersion &&
      v.kind === input.kind,
  );
  const state = oneOf(v.state, ['COMPLETED', 'REJECTED', 'PENDING']);
  requireData(
    bool(v.qualified) === (state === 'COMPLETED') &&
      (state !== 'PENDING' || input.kind === 'CLICK'),
  );
  return { receiptId: uuid(v.receiptId), state, qualified: state === 'COMPLETED' };
}

export function parseSession(value: unknown, id: string, input: SessionInput | Signal) {
  const v = object(value);
  requireData(uuid(v.commandId) === id && v.action === ('seq' in input ? 'EVENT' : input.action));
  const sessionRef = uuid(v.sessionRef);
  if ('sessionRef' in input) requireData(input.sessionRef === sessionRef);
  if ('seq' in input) requireData(v.seq === input.seq);
  else requireData(v.seq == null && (input.action !== 'CLOSE' || v.state === 'CLOSED'));
  requireData(v.policyVersion === 'session-v1');
  return {
    sessionRef,
    expiresAt: timestamp(v.expiresAt),
    state: oneOf(v.state, ['OPEN', 'CLOSED', 'EXPIRED']),
    generation: decimal(v.generation),
  };
}
export type SessionReply = ReturnType<typeof parseSession>;

export async function personalRequest(
  p: Pilot,
  path: string,
  signal?: AbortSignal,
  input?: unknown,
  params?: Record<string, string>,
  method?: 'post' | 'delete',
) {
  requireData(/^\/api\/me\/[a-zA-Z0-9/-]+$/.test(path));
  if (method === 'post') requireData(path === '/api/me/suggestions' && input !== undefined);
  if (method === 'delete') requireData(path.startsWith('/api/me/images/') && input === undefined);
  if (input instanceof Blob)
    requireData(
      path.startsWith('/api/me/images/') &&
        !method &&
        ['image/png', 'image/jpeg'].includes(input.type) &&
        input.size <= 5 * 1024 * 1024,
    );
  const response = await http.request<unknown>({
    ...exposureRequestOptions(p, signal),
    expectedPersonalScope: p.binding,
    url: path,
    params,
    method: method ?? (input === undefined ? 'get' : 'put'),
    data: input,
    headers: {
      'Cache-Control': 'no-store',
      ...(input instanceof Blob ? { 'Content-Type': input.type } : {}),
    },
  });
  if (
    signal?.aborted ||
    exposureEpoch() !== p.epoch ||
    personalScope(await resolveToken()) !== p.binding
  )
    throw new CanceledError();
  requireData(response.status === 200 || response.status === 202);
  return response.data;
}

export function uncertain(error: unknown) {
  const status = toApiError(error).status;
  return !status || status === 408 || status === 429 || status >= 500;
}

/** 写请求丢响应后仅回查同号。GET 未找到时保留原意图，由调用方决定何时原号重试。 */
async function command(p: Pilot, kind: string, id: string, input: unknown, signal?: AbortSignal) {
  const path = '/api/me/' + kind + '/' + uuid(id);
  try {
    return await personalRequest(p, path, signal, input);
  } catch (error) {
    if (signal?.aborted || !uncertain(error)) throw error;
    try {
      return await personalRequest(p, path, signal);
    } catch (check) {
      if (toApiError(check).status === 404) throw error;
      throw check;
    }
  }
}
export async function preferences(p: Pilot, signal?: AbortSignal, next?: string) {
  return parsePreferences(
    await personalRequest(
      p,
      '/api/me/preferences',
      signal,
      undefined,
      next ? { cursor: next } : undefined,
    ),
  );
}
export async function delivery(p: Pilot, id: string, input?: DeliveryInput, signal?: AbortSignal) {
  if (input?.scene === 'SEARCH') {
    requireData(input.imageRef || input.query);
    if (input.imageRef !== undefined) uuid(input.imageRef);
    if (input.query !== undefined) requireData(text(input.query, 128) === input.query.trim());
  }
  const raw = input
    ? await command(p, 'deliveries', id, input, signal)
    : await personalRequest(p, '/api/me/deliveries/' + uuid(id), signal);
  const result = parseDelivery(raw, id);
  if (input) requireData(result.items.length <= input.size);
  return result;
}
export async function feedback(p: Pilot, id: string, input: PreferenceInput, signal?: AbortSignal) {
  const v = object(await command(p, 'preference-commands', id, input, signal));
  requireData(
    uuid(v.commandId) === id &&
      v.kind === input.kind &&
      v.state === 'COMPLETED' &&
      BigInt(decimal(v.revision)) === BigInt(input.expectedVersion) + 1n,
  );
  const rule = uuid(v.ruleId);
  if (input.kind === 'REVOKE') requireData(rule === input.ruleId);
  return { revision: decimal(v.revision), rule };
}
export async function reason(p: Pilot, deliveryId: string, itemId: string, signal?: AbortSignal) {
  const v = object(
    await personalRequest(
      p,
      '/api/me/deliveries/' + uuid(deliveryId) + '/reasons/' + decimal(itemId),
      signal,
    ),
  );
  if (v.templateCode == null && v.safeLabel == null) return null;
  const code = oneOf(v.templateCode, ['TRENDING', 'SIMILAR']);
  const label = code === 'TRENDING' ? '近期热门' : '内容相似';
  requireData(label === v.safeLabel);
  return label;
}
export async function sessionCommand(
  p: Pilot,
  id: string,
  input: SessionInput | Signal,
  signal?: AbortSignal,
) {
  return parseSession(
    await command(p, 'seq' in input ? 'session-events' : 'sessions', id, input, signal),
    id,
    input,
  );
}
export async function receipt(
  p: Pilot,
  id: string,
  input: ReceiptInput,
  query: boolean,
  signal?: AbortSignal,
) {
  const raw = await personalRequest(
    p,
    '/api/me/receipts/' + uuid(id),
    signal,
    query ? undefined : input,
  );
  return parseReceipt(raw, id, input);
}

/** 刷新时只用当前身份回查操作号，不从浏览器恢复反馈内容或自动重新提交。 */
export async function preferenceCommand(p: Pilot, id: string, signal?: AbortSignal) {
  const v = object(await personalRequest(p, '/api/me/preference-commands/' + uuid(id), signal));
  requireData(uuid(v.commandId) === id && v.state === 'COMPLETED');
  return {
    revision: decimal(v.revision),
    ruleId: uuid(v.ruleId),
    kind: oneOf(v.kind, ['NOT_INTERESTED', 'LESS_CATEGORY', 'BLOCK_ITEM', 'REVOKE']),
  };
}
export async function sessionState(p: Pilot, id: string, signal?: AbortSignal) {
  const v = object(await personalRequest(p, '/api/me/sessions/' + uuid(id), signal));
  return parseSession(
    v,
    id,
    v.action === 'OPEN' ? { action: 'OPEN' } : { action: 'CLOSE', sessionRef: uuid(v.sessionRef) },
  );
}
