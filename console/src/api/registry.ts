import {
  array,
  bool,
  finite,
  integer,
  object,
  oneOf,
  requireData,
  text,
  validCommandId,
} from './contract';
import { exposureRequestOptions, type ExposureIdentity } from './exposure';
import { assertIdentity, scopedGet } from './scoped';
import { http } from './client';
import { features } from '../config/features';

export type Kind = 'models' | 'features';
export const stages = {
  REGISTERED: '已登记',
  VALIDATED: '已校验',
  BACKFILLED: '已回填',
  COMPARED: '已对照',
  APPROVED: '已批准',
  SHADOW: '影子验证',
  CANARY: '灰度验证',
  ACTIVE: '生效',
  STANDBY: '备用',
  ROLLBACK: '回滚',
  RETIRED: '退役',
};
const stage = (v: unknown) => oneOf(v, Object.keys(stages) as (keyof typeof stages)[]);
export function code(v: unknown) {
  const s = text(v, 48);
  requireData(/^[a-zA-Z0-9_-]+$/.test(s));
  return s;
}
function digest(v: unknown) {
  const s = text(v, 64);
  requireData(/^[a-f0-9]{64}$/.test(s));
  return s;
}
function row(raw: unknown) {
  const r = object(raw);
  return {
    resource: code(r.resource),
    version: code(r.version),
    state: stage(r.state),
    strategy: code(r.strategy),
    target: code(r.target),
    revision: integer(r.revision),
    digest: digest(r.digest),
  };
}
export type Row = ReturnType<typeof row>;
export function path(kind: Kind, r: Pick<Row, 'resource' | 'version'>) {
  return '/' + kind + '/' + code(r.resource) + '/versions/' + code(r.version);
}
export async function list(
  kind: Kind,
  cursor: string,
  identity: ExposureIdentity,
  signal: AbortSignal,
  artifact?: string,
) {
  const page = object(
    await scopedGet('/api/console/' + kind, identity, signal, { cursor, artifact }),
  );
  const rows = array(page.rows, 25).map(row);
  const last = rows.at(-1);
  const next = page.cursor == null ? null : text(page.cursor);
  requireData(!next || (last && next === last.resource + '/' + last.version && next !== cursor));
  return { rows, next };
}
const keys = (raw: unknown) => array(raw, 128).map(code);
function field(raw: unknown) {
  const f = object(raw);
  return {
    code: text(f.code, 64),
    type: oneOf(f.type, ['INT', 'FLOAT']),
    entity: text(f.entity, 64),
    fallback: finite(f.fallback, -Number.MAX_VALUE, Number.MAX_VALUE),
    tolerance: finite(f.tolerance),
    refresh: integer(f.refreshMs, 1),
    ttl: integer(f.ttlMs, 1),
    window: integer(f.windowMs, 1),
    source: text(f.source, 64),
    calculation: text(f.calculation, 64),
    sensitivity: text(f.sensitivity, 64),
    dependencies: array(f.dependencies, 8).map((v) => text(v, 64)),
  };
}
function probe(raw: unknown) {
  const p = object(raw);
  return {
    member: code(p.member),
    loaded: digest(p.loaded),
    inference: bool(p.inference),
    latency: bool(p.latency),
    capacity: bool(p.capacity),
    traffic: bool(p.traffic),
  };
}
export async function detail(
  kind: Kind,
  resource: string,
  version: string,
  identity: ExposureIdentity,
  signal: AbortSignal,
) {
  const data = object(
    await scopedGet('/api/console' + path(kind, { resource, version }), identity, signal),
  );
  const r = row(data.row);
  requireData(r.resource === resource && r.version === version);
  const m = object(data.manifest),
    fields = array(object(m.schema).fields, 8).map(field);
  requireData([5, 8].includes(fields.length));
  const members = keys(m.members),
    consumers = keys(m.consumers);
  const artifacts = Object.entries(object(m.artifacts)).map(([k, v]) => ({
    name: code(k),
    digest: digest(v),
  }));
  const p = data.evidence == null ? null : object(data.evidence);
  const proof = p && {
    policyRef: digest(data.policyRef),
    approvalRef: code(p.approvalRef),
    action: stage(p.action),
    digest: digest(p.digest),
    revision: integer(p.revision),
    samples: integer(p.samples),
    mismatches: integer(p.mismatches),
    compatible: bool(p.compatible),
    guardrails: bool(p.guardrails),
    previous: p.previous === '' ? '' : digest(p.previous),
    probes: array(p.probes, 128).map(probe),
  };
  const fresh = bool(data.fresh);
  const action = array(data.allowedActions, 1).map(stage)[0];
  const complete =
    proof &&
    fresh &&
    proof.digest === r.digest &&
    proof.samples > 0 &&
    !proof.mismatches &&
    proof.compatible &&
    proof.guardrails &&
    members.length > 0 &&
    members.length === proof.probes.length &&
    new Set(members).size === members.length &&
    new Set(proof.probes.map((x) => x.member)).size === members.length &&
    proof.revision === r.revision &&
    members.every((id) =>
      proof.probes.some(
        (x) =>
          x.member === id &&
          x.loaded === r.digest &&
          x.inference &&
          x.latency &&
          x.capacity &&
          (!['CANARY', 'ACTIVE', 'ROLLBACK'].includes(proof.action) || x.traffic),
      ),
    );
  const command =
    features.registryWrites &&
    action &&
    complete &&
    proof.action === action &&
    proof.revision === r.revision
      ? {
          resourceId: resource,
          targetVersion: version,
          expectedVersion: r.revision,
          scopeRef: r.strategy + '/' + r.target,
          action,
          policyRef: proof.policyRef,
          approvalRef: proof.approvalRef,
        }
      : null;
  return {
    r,
    owner: code(m.owner),
    consumers,
    members,
    fields,
    artifacts,
    proof,
    fresh,
    complete,
    command,
    dependency:
      kind === 'models'
        ? {
            resource: code(m.featureId),
            version: code(m.featureVersion),
            digest: digest(m.featureDigest),
          }
        : null,
  };
}
export type Detail = Awaited<ReturnType<typeof detail>>;
export type Command = NonNullable<Detail['command']>;
export async function receipt(
  kind: Kind,
  id: string,
  identity: ExposureIdentity,
  resource: string,
  version: string,
  command?: Command,
) {
  requireData(validCommandId(id));
  const url = '/api/console/' + kind.slice(0, -1) + '-commands/' + id;
  let raw: unknown;
  if (command) {
    requireData(features.registryWrites);
    const response = await http.put<unknown>(url, command, exposureRequestOptions(identity));
    await assertIdentity(identity);
    requireData(response.status === 200);
    raw = response.data;
  } else raw = await scopedGet(url, identity);
  const result = object(raw),
    c = object(result.command);
  requireData(
    result.commandId === id &&
      c.resourceId === resource &&
      c.targetVersion === version &&
      (!command || Object.entries(command).every(([k, v]) => c[k] === v)),
  );
  const action = stage(c.action);
  requireData(
    result.state === (action === 'ROLLBACK' ? 'ACTIVE' : action) &&
      integer(result.revision) === integer(c.expectedVersion) + 1,
  );
  return stages[action] + ' · 修订 ' + result.revision;
}
