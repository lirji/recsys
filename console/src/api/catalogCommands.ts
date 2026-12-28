import { advertiserId } from './advertiserIds';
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
  validCommandId,
} from './contract';
import { ClientError } from './errors';
import type { ExposureIdentity } from './exposure';
import { scopedGet } from './scoped';

export const commandLimit = 10;

function label(value: unknown) {
  const name = text(value, 80);
  requireData(/^[A-Z0-9_]+$/.test(name));
  return name;
}

function errorType(value: unknown) {
  return value == null ? null : label(value);
}

// 旧服务这里是 long。舍入的值不能参与任何结论，表格将它显示为未知。
function count(value: unknown) {
  if (typeof value === 'number' && Number.isInteger(value) && value > Number.MAX_SAFE_INTEGER)
    return null;
  return integer(value);
}

function common(row: Record<string, unknown>) {
  return {
    shardId: integer(row.shardId, 0, 1),
    round: integer(row.round),
    attempts: integer(row.attempts),
    errorType: errorType(row.errorType),
  };
}

function step(row: Record<string, unknown>) {
  return {
    ...common(row),
    key: text(row.stepKey, 256),
    stepId: label(row.stepId),
    state: oneOf(row.state, ['READY', 'RUNNING', 'APPLIED', 'PAUSED']),
  };
}

function event(row: Record<string, unknown>) {
  return {
    ...common(row),
    key: text(row.outboxId, 256),
    state: oneOf(row.state, ['READY', 'SENDING', 'PUBLISHED', 'PAUSED']),
    aggregateVersion: count(row.aggregateVersion),
    brokerPartition: row.brokerPartition == null ? null : integer(row.brokerPartition),
    brokerOffset: row.brokerOffset == null ? null : count(row.brokerOffset),
  };
}

function page<T extends { key: string; shardId: number }>(
  value: unknown,
  parse: (row: Record<string, unknown>) => T,
) {
  const data = object(value);
  const items = distinct(
    array(data.items, commandLimit).map((row) => parse(object(row))),
    (row) => `${row.shardId}:${row.key}`,
  );
  const nextCursor = cursor(data.nextCursor);
  const last = items[items.length - 1];
  if (nextCursor) {
    requireData(nextCursor.length <= 260 && last && nextCursor === `${last.shardId}:${last.key}`);
  }
  return { items, nextCursor };
}

export function parseCatalogCommand(value: unknown, commandId: string, owner?: string) {
  try {
    const row = object(value);
    requireData(validCommandId(commandId) && row.commandId === commandId.toLowerCase());
    const advertiser = row.advertiserId == null ? null : advertiserId(text(row.advertiserId));
    if (owner !== undefined) requireData(advertiser === advertiserId(owner));
    const summary = object(row.summary);
    const targets = object(summary.targets);
    return {
      commandId: row.commandId,
      advertiserId: advertiser,
      state: oneOf(row.state, ['ADMITTED', 'RUNNING', 'COMPLETED', 'PAUSED', 'REJECTED']),
      phase: label(row.phase),
      hasResult: bool(row.hasResult),
      errorType: errorType(row.errorType),
      steps: page(summary.steps, step),
      events: page(summary.events, event),
      targets: {
        total: count(targets.total),
        completed: count(targets.completed),
        conflicts: count(targets.conflicts),
        cancelled: count(targets.cancelled),
        paused: count(targets.paused),
        pending: count(targets.pending),
      },
    };
  } catch {
    throw new ClientError('ADVERTISER_RESPONSE_INVALID');
  }
}

export type CatalogCommand = ReturnType<typeof parseCatalogCommand>;

export async function getCatalogCommand(
  owner: string | undefined,
  commandId: string,
  identity: ExposureIdentity,
  signal: AbortSignal,
  afterStep?: string,
  afterEvent?: string,
) {
  if (!validCommandId(commandId)) throw new ClientError('BAD_REQUEST');
  const path = owner === undefined ? '' : '/' + advertiserId(owner);
  const value = await scopedGet(
    `/api/advertiser${path}/catalog-commands/${commandId.toLowerCase()}`,
    identity,
    signal,
    { afterStep, afterEvent, limit: commandLimit },
  );
  return parseCatalogCommand(value, commandId, owner);
}
