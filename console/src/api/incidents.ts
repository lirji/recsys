import { features } from '../config/features';
import { alertLevels, alertSources, sourceFilter, type AlertSource } from './alerts';
import {
  array,
  bool,
  cursor,
  distinct,
  identifier,
  object,
  oneOf,
  requireData,
  text,
  timestamp,
} from './contract';
import { ClientError } from './errors';
import type { ExposureIdentity } from './exposure';
import { traceCandidate } from './observations';
import { scopedGet } from './scoped';

const root = '/api/console/incidents';
export const incidentStates = ['OPEN', 'ACKNOWLEDGED', 'RESOLVED'] as const;
export const stateNames = { OPEN: '待处理', ACKNOWLEDGED: '处理中', RESOLVED: '已恢复' } as const;
export const incidentActions = ['CLAIM', 'TRANSFER', 'RESOLVE'] as const;
export const actionNames = { CLAIM: '认领', TRANSFER: '移交', RESOLVE: '标记恢复' } as const;
export type IncidentAction = (typeof incidentActions)[number];
export type LogWindow = { fromMs: number; toMs: number };
export type IncidentFilter = {
  source?: AlertSource;
  state?: (typeof incidentStates)[number];
  fromMs?: number;
  toMs?: number;
};
export const logDay = 86400000;
export function validLogWindow({ fromMs, toMs }: LogWindow) {
  return (
    Number.isSafeInteger(fromMs) &&
    Number.isSafeInteger(toMs) &&
    fromMs >= 0 &&
    toMs > fromMs &&
    toMs <= 8640000000000000 &&
    toMs - fromMs <= logDay
  );
}

export function incidentSearch(params: URLSearchParams) {
  const state = incidentStates.find((s) => s === params.get('state'));
  const source = sourceFilter(params.get('source'));
  const hasWindow = params.has('fromMs') || params.has('toMs');
  const validNumber = (key: string) => {
    const raw = params.get(key);
    return raw && /^\d+$/.test(raw) ? Number(raw) : NaN;
  };
  const window = hasWindow
    ? { fromMs: validNumber('fromMs'), toMs: validNumber('toMs') }
    : undefined;
  const at = validNumber('atMs');
  const invalid = !!(
    (params.has('source') && !source) ||
    (params.has('state') && !state) ||
    (window && !validLogWindow(window)) ||
    ['source', 'state', 'fromMs', 'toMs'].some((key) => params.getAll(key).length > 1)
  );
  const atMs = window && at >= window.fromMs && at <= window.toMs ? at : undefined;
  return { invalid, atMs, window, filter: { source, state, ...window } satisfies IncidentFilter };
}

function parseIncident(raw: unknown) {
  const row = object(raw);
  const openedAt = timestamp(row.openedAt);
  const lastSeenAt = timestamp(row.lastSeenAt);
  requireData(lastSeenAt >= openedAt);
  return {
    incidentId: identifier(row.incidentId),
    source: oneOf(row.source, alertSources),
    severity: oneOf(row.severity, alertLevels),
    openedAt,
    lastSeenAt,
    state: oneOf(row.state, incidentStates),
    version: identifier(row.version),
    assigneeLabel: row.assigneeLabel === null ? null : text(row.assigneeLabel),
  };
}
export type Incident = ReturnType<typeof parseIncident>;
export function parseIncidentPage(raw: unknown, filter: IncidentFilter) {
  const row = object(raw);
  const items = distinct(array(row.items, 20).map(parseIncident), (item) => item.incidentId);
  for (const item of items) {
    requireData(
      (!filter.source || item.source === filter.source) &&
        (!filter.state || item.state === filter.state),
    );
    if (filter.fromMs !== undefined && filter.toMs !== undefined)
      requireData(item.openedAt <= filter.toMs && item.lastSeenAt >= filter.fromMs);
  }
  return { items, nextCursor: cursor(row.nextCursor) };
}

export function parseDetail(raw: unknown, expected: Incident) {
  const row = object(raw);
  const incident = parseIncident(raw);
  requireData(
    incident.incidentId === expected.incidentId &&
      incident.openedAt === expected.openedAt &&
      incident.source === expected.source,
  );
  const allowedActions = distinct(
    array(row.allowedActions, 3).map((v) => oneOf(v, incidentActions)),
    (v) => v,
  );
  requireData(incident.state !== 'RESOLVED' || !allowedActions.length);
  const assignees = distinct(
    array(row.assignees, 100).map((raw) => {
      const person = object(raw);
      return { id: identifier(person.id), label: text(person.label) };
    }),
    (r) => r.id,
  );
  const timeline = array(row.timeline, 200)
    .map((raw) => {
      const entry = object(raw);
      const atMs = timestamp(entry.atMs);
      requireData(atMs >= incident.openedAt);
      return {
        atMs,
        action: oneOf(entry.action, ['OPEN', ...incidentActions]),
        actorLabel: text(entry.actorLabel),
      };
    })
    .sort((a, b) => a.atMs - b.atMs);
  return {
    ...incident,
    allowedActions,
    assignees,
    timeline,
    summary: text(row.summary, 1000),
    canReadLogs: bool(row.canReadLogs),
  };
}
export type IncidentDetail = ReturnType<typeof parseDetail>;

export function parseLogs(raw: unknown, id: string, range: LogWindow, traceId?: string) {
  const row = object(raw);
  requireData(row.incidentId === id && validLogWindow(range));
  const items = array(row.items, 100)
    .map((raw) => {
      const entry = object(raw);
      const atMs = timestamp(entry.atMs);
      const trace = entry.traceId === null ? null : text(entry.traceId, 32).toLowerCase();
      requireData(
        atMs >= range.fromMs &&
          atMs <= range.toMs &&
          (trace === null || traceCandidate(trace)) &&
          (!traceId || trace === traceId.toLowerCase()),
      );
      return {
        atMs,
        service: identifier(entry.service),
        level: oneOf(entry.level, alertLevels),
        summary: text(entry.summary, 600),
        traceId: trace,
      };
    })
    .sort((a, b) => b.atMs - a.atMs);
  return { items, truncated: bool(row.truncated) };
}
export async function getIncidents(
  identity: ExposureIdentity,
  filter: IncidentFilter,
  after: string | undefined,
  signal: AbortSignal,
) {
  if (!features.incidents) throw new ClientError('FORBIDDEN');
  if (filter.state !== undefined) oneOf(filter.state, incidentStates);
  if (filter.source !== undefined) oneOf(filter.source, alertSources);
  if (filter.fromMs !== undefined || filter.toMs !== undefined)
    requireData(validLogWindow({ fromMs: timestamp(filter.fromMs), toMs: timestamp(filter.toMs) }));
  const data = await scopedGet(root, identity, signal, {
    limit: 20,
    ...filter,
    cursor: cursor(after) ?? undefined,
  });
  return parseIncidentPage(data, filter);
}
export async function getIncident(
  identity: ExposureIdentity,
  expected: Incident,
  signal: AbortSignal,
) {
  if (!features.incidents) throw new ClientError('FORBIDDEN');
  const path = root + '/' + encodeURIComponent(identifier(expected.incidentId));
  return parseDetail(await scopedGet(path, identity, signal), expected);
}
export async function getIncidentLogs(
  identity: ExposureIdentity,
  incident: IncidentDetail,
  range: LogWindow,
  traceId: string | undefined,
  signal: AbortSignal,
) {
  if (!features.incidents || !incident.canReadLogs) throw new ClientError('FORBIDDEN');
  if (!validLogWindow(range) || (traceId !== undefined && !traceCandidate(traceId)))
    throw new ClientError('BAD_REQUEST');
  const path = root + '/' + encodeURIComponent(identifier(incident.incidentId)) + '/logs';
  const result = await scopedGet(path, identity, signal, {
    ...range,
    traceId: traceId?.toLowerCase(),
  });
  return parseLogs(result, incident.incidentId, range, traceId);
}

export function acceptsAction(detail: IncidentDetail, action: IncidentAction, assigneeId?: string) {
  return (
    detail.state !== 'RESOLVED' &&
    detail.allowedActions.includes(action) &&
    (action === 'TRANSFER'
      ? detail.assignees.some((p) => p.id === assigneeId)
      : assigneeId === undefined)
  );
}
/** 确认依据同时包括版本、当前处理人和所选候选人，避免意图偷换。最终由服务端原子比较。 */
export function sameIntent(
  previous: IncidentDetail,
  fresh: IncidentDetail,
  action: IncidentAction,
  assigneeId?: string,
) {
  return (
    previous.incidentId === fresh.incidentId &&
    previous.version === fresh.version &&
    previous.state === fresh.state &&
    previous.assigneeLabel === fresh.assigneeLabel &&
    acceptsAction(previous, action, assigneeId) &&
    acceptsAction(fresh, action, assigneeId) &&
    (action !== 'TRANSFER' ||
      previous.assignees.find((a) => a.id === assigneeId)?.label ===
        fresh.assignees.find((a) => a.id === assigneeId)?.label)
  );
}
