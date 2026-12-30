import { http, toApiError } from './client';
import { advertiserId } from './advertiserIds';
import { assertIdentity, scopedGet } from './scoped';
import { exposureRequestOptions, type ExposureIdentity } from './exposure';
import {
  array,
  bool,
  cursor,
  identifier,
  object,
  oneOf,
  requireData,
  text,
  validCommandId,
} from './contract';
import { features } from '../config/features';

export const labels = {
  campaigns: '投放计划',
  simulation: '投放模拟',
  conversions: '转化核对',
  finance: '资金与对账',
};
export type Area = keyof typeof labels;
export type Row = Record<string, unknown>;
export const id = (v: unknown) => advertiserId(text(v, 19));
export const count = (v: unknown) => advertiserId(text(v, 19), true);
export function uid(v: unknown) {
  requireData(validCommandId(v));
  return v;
}
export function amount(v: unknown, signed = false) {
  const s = text(v, 30);
  requireData((signed ? /^-?(0|[1-9]\d*)(\.\d{1,6})?$/ : /^(0|[1-9]\d*)(\.\d{1,6})?$/).test(s));
  return s;
}
export function validAmount(s: string, zero = false, max = 9000000000n) {
  if (!/^(0|[1-9]\d{0,9})(\.\d{1,6})?$/.test(s)) return false;
  const [whole, part = ''] = s.split('.');
  const n = BigInt(whole + part.padEnd(6, '0'));
  return (zero || n > 0n) && n <= max * 1000000n;
}
export function time(v: unknown) {
  const ms = Number(count(v));
  requireData(ms > 0 && ms <= 253402300799999);
  return new Date(ms + 28800000).toISOString().slice(0, 19).replace('T', ' ');
}
export function digest(v: unknown) {
  const s = text(v);
  requireData(/^[a-f0-9]{64}$/.test(s));
  return s;
}
export function access(raw: unknown, owner: string) {
  const o = object(raw);
  requireData(id(o.advertiserId) === owner && o.traffic === 'ISOLATED');
  const view = {
    campaigns: features.campaigns && bool(o.campaignView),
    simulation: features.simulation && bool(o.simulationView),
    conversions: features.conversions && bool(o.conversionView),
    finance: features.finance && bool(o.financeRead),
  };
  return {
    view,
    edit: view.campaigns && features.campaignWrites && bool(o.campaignEdit),
    run: view.simulation && features.simulationWrites && bool(o.simulationRun),
    make: view.finance && features.financeWrites && bool(o.financeMake),
    review: view.finance && features.financeWrites && bool(o.financeReview),
  };
}
export type Access = ReturnType<typeof access>;
export const base = (owner: string) => '/api/advertiser/' + id(owner);
export const commandPath = {
  campaigns: 'campaign-commands',
  simulation: 'simulation-commands',
  finance: 'finance/commands',
};
export type Writable = keyof typeof commandPath;
export type Scope = {
  owner: string;
  identity: ExposureIdentity;
  permissions: Access;
  revoked: () => void;
};
export function revokeOnError(e: unknown, scope: Scope) {
  if ([401, 403].includes(toApiError(e).status ?? 0)) scope.revoked();
}
export async function read<T>(
  s: Scope,
  path: string,
  parse: (v: unknown) => T,
  signal?: AbortSignal,
  params?: Record<string, string | number | undefined>,
) {
  try {
    return parse(await scopedGet(base(s.owner) + '/' + path, s.identity, signal, params));
  } catch (e) {
    revokeOnError(e, s);
    throw e;
  }
}
export function page<T>(v: unknown, parse: (r: Row) => T) {
  const p = object(v);
  return { items: array(p.items, 20).map((o) => parse(object(o))), next: cursor(p.nextCursor) };
}
export const financeStates = [
  'REVIEW',
  'QUEUED',
  'UNKNOWN',
  'POSTED',
  'DECLINED',
  'REJECTED',
  'APPLIED',
] as const;
export const financeActions = ['TOP_UP', 'REFUND', 'REVERSE', 'APPROVE', 'REJECT'] as const;
export const runStates = [
  'QUEUED',
  'RUNNING',
  'SUCCEEDED',
  'FAILED',
  'CANCELLED',
  'EXPIRED',
  'REVOKED',
] as const;
export function financeReceipt(r: Row) {
  const action = oneOf(r.action, financeActions);
  const target = r.targetCommandId == null ? null : uid(r.targetCommandId);
  requireData((action === 'APPROVE' || action === 'REJECT') === !!target);
  return {
    id: uid(r.commandId),
    action,
    state: oneOf(r.state, financeStates),
    amount: amount(r.amount),
    original: r.originalRef == null ? null : identifier(r.originalRef),
    target,
    reason: identifier(r.reasonCode),
    version: count(r.expectedVersion),
    sha: digest(r.conditionSha),
    mine: bool(r.mine),
    submitted: time(r.submittedMs),
    updated: time(r.updatedMs),
  };
}
export function receipt(raw: unknown, owner: string, area: Writable, key: string, intent?: Row) {
  const r = object(raw);
  requireData(uid(r.commandId) === key);
  if (area === 'campaigns') {
    requireData(id(r.advertiserId) === owner);
    const resource = id(r.resourceRef),
      kind = oneOf(r.kind, ['CAMPAIGN', 'GROUP', 'AD']);
    if (intent)
      requireData(
        resource === intent.resourceRef &&
          kind === intent.kind &&
          BigInt(id(r.revision)) === BigInt(count(intent.expectedVersion)) + 1n,
      );
    return {
      state: oneOf(r.phase, ['PENDING', 'EFFECTIVE']),
      detail: kind + ' #' + resource + ' · 目录版本 ' + id(r.version) + ' · 修订 ' + id(r.revision),
    };
  }
  if (area === 'simulation') {
    const run = uid(r.runId),
      action = oneOf(r.action, ['START', 'CANCEL']);
    requireData(action === 'START' ? run === key : run !== key);
    if (intent) requireData(action === intent.action && run === (intent.runId ?? key));
    return { state: oneOf(r.state, runStates), detail: '运行号 ' + run };
  }
  const f = financeReceipt(r);
  if (intent)
    requireData(
      f.action === intent.action &&
        f.version === intent.expectedVersion &&
        f.target === (intent.targetCommandId ?? null) &&
        f.original === (intent.originalRef ?? null) &&
        amount(intent.amount)
          .replace(/(\.\d*?)0+$/, '$1')
          .replace(/\.$/, '') === f.amount.replace(/(\.\d*?)0+$/, '$1').replace(/\.$/, '') &&
        (!f.target || intent.conditionSha === f.sha),
    );
  return {
    state: f.state,
    detail: f.amount + ' 元' + (f.target ? ' · 原申请 ' + f.target : ''),
    target: f.target,
  };
}
export async function submit(
  s: Scope,
  area: Writable,
  key: string,
  intent: Row,
  signal: AbortSignal,
) {
  const a = s.permissions;
  requireData(
    area === 'campaigns'
      ? a.edit
      : area === 'simulation'
        ? a.run
        : ['APPROVE', 'REJECT'].includes(String(intent.action))
          ? a.review
          : a.make,
  );
  await assertIdentity(s.identity, signal);
  const headers =
    area === 'campaigns'
      ? { 'X-Catalog-Command-Id': key, 'X-Catalog-Advertiser-Id': s.owner }
      : undefined;
  const response = await http.put<unknown>(
    base(s.owner) + '/' + commandPath[area] + '/' + uid(key),
    intent,
    { ...exposureRequestOptions(s.identity, signal), headers },
  );
  await assertIdentity(s.identity, signal);
  requireData(response.status === 200 || response.status === 202);
  return receipt(response.data, s.owner, area, key, intent);
}
