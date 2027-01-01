import { features } from '../config/features';
import { http } from './client';
import {
  array,
  bool,
  distinct,
  identifier,
  object,
  oneOf,
  requireData,
  text,
  validCommandId,
} from './contract';
import { ClientError } from './errors';
import { exposureRequestOptions, type ExposureIdentity } from './exposure';
import { assertIdentity, scopedGet } from './scoped';

export const jobActions = ['VALIDATE', 'RUN', 'RESUME', 'CANCEL'] as const;
export type JobAction = (typeof jobActions)[number];
export const runStates = ['PENDING', 'RUNNING', 'SUCCEEDED', 'FAILED', 'CANCELLED'] as const;
const transitions = ['ACCEPTED', 'RUNNING', 'SUCCEEDED', 'PAUSED', 'REJECTED'] as const;
const statuses = ['PASSED', 'BREACHED', 'NO_DATA', 'STALE', 'UNKNOWN'] as const;
export const jobPath = '/api/console/job-commands';
const jobsPath = '/api/console/jobs';
const planPath = '/api/console/job-plans';

export function iso(v: unknown) {
  const s = text(v, 40);
  requireData(
    /^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d{1,9})?Z$/.test(s) &&
      Number.isFinite(Date.parse(s)) &&
      new Date(s).toISOString().slice(0, 19) === s.slice(0, 19),
  );
  return s;
}
export function sha(v: unknown) {
  requireData(typeof v === 'string' && /^[a-f0-9]{64}$/.test(v));
  return v;
}
function counter(v: unknown) {
  requireData(typeof v === 'string' && /^(0|[1-9]\d{0,18})$/.test(v));
  return v;
}
function commandId(v: unknown) {
  requireData(validCommandId(v));
  return v;
}
function allowed() {
  if (!features.jobRuns) throw new ClientError('FORBIDDEN');
}

function plan(value: unknown) {
  const v = object(value);
  const runId = v.runId == null ? null : commandId(v.runId);
  const state = v.state == null ? null : oneOf(v.state, runStates);
  requireData((runId === null) === (state === null) && (runId === null) === (v.version === '0'));
  requireData(iso(v.window).length === 20);
  return {
    planId: sha(v.planId),
    pipeline: oneOf(v.pipeline, ['RELEASE_AUDIT']),
    datasetId: sha(v.datasetId),
    inputDigest: sha(v.inputDigest),
    window: v.window as string,
    revision: counter(v.revision),
    runId,
    state,
    version: counter(v.version),
    createdAt: iso(v.createdAt),
  };
}
function registered(v: unknown) {
  return { ...plan(v), validated: bool(object(v).validated) };
}
function run(value: unknown) {
  const v = object(value),
    p = plan(v);
  requireData(p.runId && p.state);
  requireData(p.state === 'SUCCEEDED' || v.baseReady == null);
  const blocked =
    v.blocked == null || v.blocked === '' ? [] : text(v.blocked, 512).split(',').map(identifier);
  return {
    ...p,
    runId: p.runId,
    state: p.state,
    recordedAt: v.recordedAt == null ? null : iso(v.recordedAt),
    rankSha: v.rankSha == null ? null : sha(v.rankSha),
    featureRelease: v.featureRelease == null ? null : text(v.featureRelease, 256),
    featureSha: v.featureSha == null ? null : sha(v.featureSha),
    finishedAt: v.finishedAt == null ? null : iso(v.finishedAt),
    expired: bool(v.expired),
    fence: counter(v.fence),
    leaseUntil: v.leaseUntil == null ? null : iso(v.leaseUntil),
    failureCode: v.failureCode == null ? null : identifier(v.failureCode),
    baseReady: v.baseReady == null ? null : bool(v.baseReady),
    blocked,
  };
}

/** 提交前只放行固定计划和服务端回给客户端的业务窗口，不传文件路径、操作者或命令行。 */
export function validateJobIntent(
  planId: string,
  action: JobAction,
  version: string,
  changes: unknown,
) {
  const v = object(changes);
  const existing = action === 'CANCEL' || action === 'RESUME';
  requireData(sha(v.planId) === planId && v.pipeline === 'RELEASE_AUDIT' && sha(v.datasetId));
  requireData(iso(v.window).length === 20 && Date.parse(v.window as string) > 0);
  requireData(
    existing
      ? validCommandId(v.runId) && /^[1-9][0-9]{0,17}$/.test(version)
      : !('runId' in v) && version === '0',
  );
  requireData(
    Object.keys(v).every((k) => ['planId', 'pipeline', 'datasetId', 'window', 'runId'].includes(k)),
  );
}

export function jobReceipt(value: unknown) {
  const v = object(value);
  requireData(v.action !== 'VALIDATE' || v.resultRef == null);
  requireData(v.state !== 'SUCCEEDED' || v.action === 'VALIDATE' || validCommandId(v.resultRef));
  return {
    commandId: commandId(v.commandId),
    resourceId: sha(v.resourceId),
    action: oneOf(v.action, jobActions),
    state: oneOf(v.state, transitions),
    version: counter(v.version),
    updatedAt: iso(v.updatedAt),
    resultRef: v.resultRef == null ? null : commandId(v.resultRef),
    reasonCode: v.reasonCode == null ? null : identifier(v.reasonCode),
  };
}
export type JobReceipt = ReturnType<typeof jobReceipt>;
export type Job = ReturnType<typeof run>;
export type JobPlan = ReturnType<typeof registered>;

export function parseJobDetail(data: unknown, id: string) {
  const d = object(data);
  const row = run(d.run);
  requireData(row.runId === id);
  const steps = distinct(
    array(d.steps, 64).map((x) => {
      const v = object(x);
      const parts = counter(v.parts),
        committed = counter(v.committed);
      requireData(BigInt(parts) > 0 && BigInt(committed) <= BigInt(parts));
      return {
        step: identifier(v.step),
        parts,
        committed,
        state: oneOf(v.state, [...runStates, 'SKIPPED']),
        checkpointRef: v.checkpointRef == null ? null : sha(v.checkpointRef),
        updatedAt: iso(v.updatedAt),
      };
    }),
    (s) => s.step,
  );
  const attempts = distinct(
    array(d.attempts, 100).map((x) => {
      const v = object(x);
      return {
        fence: counter(v.fence),
        state: oneOf(v.state, ['RUNNING', 'EXPIRED', 'SUCCEEDED', 'CANCELLED', 'FAILED']),
        triggerRef: text(v.triggerRef),
        traceId: identifier(v.traceId),
        startedAt: iso(v.startedAt),
        finishedAt: v.finishedAt == null ? null : iso(v.finishedAt),
        failureCode: v.failureCode == null ? null : identifier(v.failureCode),
      };
    }),
    (a) => a.fence,
  );
  const metrics = distinct(
    array(d.metrics, 256).map((x) => {
      const v = object(x);

      const threshold = text(v.threshold, 32);
      requireData(
        v.status === v.currentStatus || (v.status === 'PASSED' && v.currentStatus === 'STALE'),
      );
      requireData(
        v.status !== 'PASSED' ||
          (v.denominator !== '0' && Date.parse(iso(v.validUntil)) > Date.parse(iso(v.observedAt))),
      );

      requireData(/^\d+(\.\d+)?$/.test(threshold));
      return {
        metric: identifier(v.metric),
        strategy: identifier(v.strategy),
        source: identifier(v.source),
        target: identifier(v.target),
        policy: identifier(v.policy),
        observedAt: iso(v.observedAt),
        validUntil: iso(v.validUntil),
        required: bool(v.required),
        numerator: counter(v.numerator),
        denominator: counter(v.denominator),
        threshold,
        direction: oneOf(v.direction, ['MIN', 'MAX']),
        status: oneOf(v.status, statuses),
        currentStatus: oneOf(v.currentStatus, statuses),
        alarm: v.alarm == null ? null : bool(v.alarm),
        transition: v.transition == null ? null : oneOf(v.transition, ['OPEN', 'RECOVER']),
      };
    }),
    (m) => m.strategy + '/' + m.metric,
  );
  requireData(
    new Set(metrics.map((m) => m.target + '/' + m.policy)).size <= 1 &&
      (row.baseReady !== true ||
        (metrics.some((m) => m.strategy === 'ALL' && m.required) &&
          metrics.every(
            (m) => m.strategy !== 'ALL' || !m.required || m.currentStatus === 'PASSED',
          ))),
  );
  return { run: row, steps, attempts, moreAttempts: bool(d.moreAttempts), metrics };
}
export type RunDetail = ReturnType<typeof parseJobDetail>;

async function page<T>(
  identity: ExposureIdentity,
  url: string,
  parse: (v: unknown) => T,
  key: (row: T) => string,
  signal: AbortSignal,
  cursor?: string,
  state?: string,
) {
  allowed();
  const root = object(
    await scopedGet(url, identity, signal, { limit: 20, cursor, state: state || undefined }),
  );
  requireData(root.coverage === 'CREATED_BY_CUTOFF_CURRENT_STATE');
  return {
    items: distinct(array(root.items, 20).map(parse), key),
    nextCursor: root.nextCursor == null ? null : commandId(root.nextCursor),
    asOf: iso(root.asOf),
  };
}

export const listJobs = (i: ExposureIdentity, s: AbortSignal, c?: string, state?: string) =>
  page(i, jobsPath, run, (r) => r.runId, s, c, state);
export const listPlans = (i: ExposureIdentity, s: AbortSignal, c?: string) =>
  page(i, planPath, registered, (p) => p.planId, s, c);
export const listJobCommands = (i: ExposureIdentity, s: AbortSignal, c?: string) =>
  page(i, jobPath, jobReceipt, (r) => r.commandId, s, c);
export async function jobDetail(i: ExposureIdentity, s: AbortSignal, id: string) {
  allowed();
  return parseJobDetail(await scopedGet(jobsPath + '/' + commandId(id), i, s), id);
}
export async function permissions(i: ExposureIdentity, s: AbortSignal) {
  if (!features.jobCommands) return [];
  return distinct(
    array(await scopedGet('/api/console/job-access', i, s), 4).map((x) => oneOf(x, jobActions)),
    (x) => x,
  );
}

/** 已受理和处理中的回查仍是 202，只能据服务端回执认定终态。 */
export async function checkJobReceipt(identity: ExposureIdentity, id: string, signal: AbortSignal) {
  allowed();
  const response = await http.get<unknown>(jobPath + '/' + commandId(id), {
    ...exposureRequestOptions(identity, signal),
    headers: { 'Cache-Control': 'no-store' },
  });
  await assertIdentity(identity, signal);
  const r = jobReceipt(response.data);
  requireData(
    r.commandId === id &&
      response.status === (['ACCEPTED', 'RUNNING'].includes(r.state) ? 202 : 200),
  );
  return r;
}
