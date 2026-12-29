import { features } from '../config/features';
import {
  array,
  bool,
  distinct,
  finite,
  identifier,
  integer,
  object,
  oneOf,
  requireData,
  timestamp,
} from './contract';
import { ClientError } from './errors';
import type { ExposureIdentity } from './exposure';
import { sha } from './jobs';
import { scopedGet } from './scoped';

const reasons = [
  'READY',
  'ABSENT',
  'INVALID',
  'WARMING',
  'AMBIGUOUS',
  'UNLISTED',
  'DUPLICATE_BOOT',
  'MISSING',
  'STALE',
  'VERSION_MISMATCH',
  'MISMATCH',
  'MIXED',
] as const;

function execution(value: unknown, at: number, total: number, ready: number) {
  const v = object(value);
  const from = integer(v.from, 1),
    observedAt = integer(v.observedAt, from);
  const requested = integer(v.requested),
    adopted = integer(v.adopted, 0, requested),
    fallback = integer(v.fallback);
  requireData(
    v.schemaVersion === 1 &&
      observedAt === Math.floor(at / 1000) &&
      observedAt - from < 300 &&
      requested - adopted === fallback &&
      v.members === total,
  );
  const lanes = Object.entries(object(v.lanes))
    .map(([name, data]) => {
      const lane = object(data);
      const requested = integer(lane.requested);
      const returned = integer(lane.returned);
      return {
        name: identifier(name),
        requested,
        onTime: integer(lane.onTime, 0, requested),
        returned,
        unique: integer(lane.unique, 0, returned),
      };
    })
    .sort((a, b) => a.name.localeCompare(b.name));
  requireData(lanes.length <= 64);
  return {
    from,
    observedAt,
    requested,
    adopted,
    fallback,
    features: identifier(v.featureRelease),
    scope: identifier(v.scope),
    instance: identifier(v.instance),
    rank: sha(v.rankSha),
    matching: integer(v.ready, 0, ready),
    lanes,
  };
}

/** 只在成员清单、计数、探针和版本证据一致时认可就绪，空清单不产生百分比。 */
export function parseReadiness(value: unknown) {
  const v = object(value);
  requireData(v.host === 'rec-engine' && v.strategy === 'onnx');
  const asOf = timestamp(v.asOf);
  const members = distinct(
    array(v.members, 1024).map((item) => {
      const m = object(item);
      const reason = oneOf(m.reason, reasons);
      const observed = m.observedMs == null ? null : integer(m.observedMs, 1, asOf);
      const last = m.lastSuccessMs == null ? null : integer(m.lastSuccessMs, 1, asOf);
      const expected = bool(m.expected),
        loaded = bool(m.loaded);
      const version = m.version == null ? null : identifier(m.version);
      const target = m.target == null ? null : identifier(m.target);
      const probe = m.probe == null ? null : sha(m.probe);
      const artifact = m.artifact == null ? null : sha(m.artifact);
      requireData(
        reason !== 'READY' ||
          (expected &&
            loaded &&
            version &&
            target === version &&
            probe &&
            artifact &&
            observed &&
            last),
      );
      return {
        instance: identifier(m.instance),
        expected,
        loaded,
        version,
        target,
        reason,
        probe,
        artifact,
        observed,
        last,
      };
    }),
    (r) => r.instance,
  );
  const expected = members.filter((m) => m.expected).length;
  const ready = members.filter((m) => m.reason === 'READY');
  const complete = expected > 0 && expected === ready.length && expected === members.length;
  requireData(
    v.expected === expected &&
      v.ready === ready.length &&
      v.complete === complete &&
      new Set(members.map((m) => m.target)).size <= 1 &&
      new Set(ready.map((m) => m.probe + '/' + m.artifact)).size <= 1 &&
      (expected === 0
        ? v.coverage == null
        : Math.abs(finite(v.coverage, 0, 1) - ready.length / expected) < 1e-9),
  );
  const window =
    v.execution == null ? null : execution(v.execution, asOf, members.length, ready.length);
  if (window)
    requireData(window.matching <= ready.filter((m) => m.artifact === window.rank).length);
  return { asOf, expected, ready: ready.length, complete, members, window };
}

export async function getReadiness(identity: ExposureIdentity, signal: AbortSignal) {
  if (!features.readiness) throw new ClientError('FORBIDDEN');
  return parseReadiness(await scopedGet('/api/console/readiness', identity, signal));
}
