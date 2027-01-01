import { http } from './client';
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
  validCommandId,
} from './contract';
import { exposureRequestOptions, type ExposureIdentity } from './exposure';
import { assertIdentity } from './scoped';

const modes = ['NATURAL', 'RANK', 'RECALL', 'FEED', 'ADS'] as const;
const statuses = [
  'OK',
  'EMPTY',
  'FALLBACK',
  'UNAVAILABLE',
  'TIMEOUT',
  'REJECTED',
  'UNSUPPORTED',
] as const;

function exact(value: unknown, keys: string[], optional: string[] = []) {
  const o = object(value);
  requireData(
    keys.every((k) => Object.prototype.hasOwnProperty.call(o, k)) &&
      Object.keys(o).every((k) => keys.includes(k) || optional.includes(k)),
  );
  return o;
}
function hash(v: unknown) {
  requireData(typeof v === 'string' && /^[a-f0-9]{64}$/.test(v));
  return v;
}
function id(v: unknown) {
  requireData(
    typeof v === 'string' && /^[1-9][0-9]{0,18}$/.test(v) && BigInt(v) <= 9223372036854775807n,
  );
  return v;
}
const codes = (v: unknown) => distinct(array(v, 100).map(identifier), (s) => s);

export function capabilities(value: unknown) {
  const response = exact(value, ['revision', 'options']);
  const options = array(response.options, 100).map((raw) => {
    const o = exact(raw, [
      'mode',
      'scene',
      'fixtureRef',
      'ranks',
      'reranks',
      'channels',
      'scenarioRefs',
    ]);
    const mode = oneOf(o.mode, modes);
    const ranks = codes(o.ranks),
      reranks = codes(o.reranks),
      channels = codes(o.channels),
      scenarioRefs = codes(o.scenarioRefs);
    if (mode === 'RANK' || mode === 'NATURAL')
      requireData(ranks.length && reranks.length && !channels.length && !scenarioRefs.length);
    else if (mode === 'RECALL')
      requireData(channels.length >= 2 && !ranks.length && !reranks.length && !scenarioRefs.length);
    else requireData(scenarioRefs.length && !ranks.length && !reranks.length && !channels.length);
    return {
      mode,
      scene: identifier(o.scene),
      fixtureRef: identifier(o.fixtureRef),
      ranks,
      reranks,
      channels,
      scenarioRefs,
    };
  });
  return {
    revision: identifier(response.revision),
    options: distinct(options, (o) => JSON.stringify([o.mode, o.scene, o.fixtureRef])),
  };
}
export type Option = ReturnType<typeof capabilities>['options'][number];
export type Choice =
  { rank: string; rerank: string } | { channel: string } | { scenarioRef: string };
export function choices(o: Option): Choice[] {
  if (o.channels.length) return o.channels.map((channel) => ({ channel }));
  if (o.scenarioRefs.length) return o.scenarioRefs.map((scenarioRef) => ({ scenarioRef }));
  return o.ranks.flatMap((rank) => o.reranks.map((rerank) => ({ rank, rerank })));
}
export const strategy = (side: Choice) =>
  'rank' in side
    ? side.rank + '/' + side.rerank
    : 'channel' in side
      ? side.channel
      : side.scenarioRef;

export interface Compare {
  revision: string;
  mode: Option['mode'];
  scene: string;
  fixtureRef: string;
  size: number;
  sides: Choice[];
}
export function result(value: unknown, request: Compare, batchId?: string) {
  const r = exact(
    value,
    ['batchId', 'mode', 'revision', 'observedAt', 'inputDigest', 'sides', 'comparable', 'reasons'],
    ['preRankDigest', 'diff'],
  );
  requireData(
    validCommandId(r.batchId) &&
      (!batchId || r.batchId === batchId) &&
      r.mode === request.mode &&
      r.revision === request.revision,
  );
  const digest = hash(r.inputDigest);
  if (r.mode === 'RANK') hash(r.preRankDigest);
  const sides = array(r.sides, 2).map((raw, index) => {
    const s = exact(
      raw,
      ['requested', 'served', 'status', 'inputDigest', 'items', 'stages'],
      ['artifact', 'reason'],
    );
    const status = oneOf(s.status, statuses);
    requireData(
      request.sides[index] &&
        strategy(request.sides[index]) === s.requested &&
        s.inputDigest === digest,
    );
    const served = String(s.served);
    requireData(typeof s.served === 'string' && /^[a-zA-Z0-9_./-]{1,100}$/.test(served));
    if (status === 'OK') requireData(s.requested === served);
    if (s.artifact !== undefined) identifier(s.artifact);
    const stages = array(s.stages, 20).map((raw) => {
      const t = exact(raw, ['name', 'elapsedMs']);
      return { name: identifier(t.name), ms: finite(t.elapsedMs) };
    });
    const items = array(s.items, request.size).map((raw, i) => {
      const ad = object(raw).simulated === true;
      const item = ad
        ? exact(raw, ['fixtureItemRef', 'position', 'simulated'])
        : exact(raw, ['itemId', 'position'], ['score']);
      requireData(
        item.position === i + 1 && (ad ? r.mode === 'ADS' || r.mode === 'FEED' : r.mode !== 'ADS'),
      );
      if (item.score !== undefined) finite(item.score, -Number.MAX_VALUE);
      return { ad, ref: ad ? identifier(item.fixtureItemRef) : id(item.itemId) };
    });
    requireData(status === 'OK' ? items.length > 0 : status === 'FALLBACK' || !items.length);
    return {
      requested: s.requested,
      served,
      artifact: s.artifact === undefined ? undefined : identifier(s.artifact),
      status,
      reason: s.reason === undefined ? '' : identifier(s.reason),
      stages,
      items: distinct(items, (i) => i.ref),
    };
  });
  requireData(sides.length === request.sides.length);
  const comparable = bool(r.comparable);
  let comparison = '';
  if (comparable) {
    requireData(
      sides.length === 2 && sides.every((s) => s.status === 'OK' || s.status === 'EMPTY'),
    );
    if (r.mode === 'RECALL') {
      const d = exact(r.diff, ['intersection', 'onlyA', 'onlyB', 'union', 'jaccard']);
      const [a, b] = sides.map((s) => s.items.map((i) => i.ref));
      const common = a.filter((x) => b.includes(x)).length,
        union = a.length + b.length - common;
      requireData(
        d.intersection === common &&
          d.onlyA === a.length - common &&
          d.onlyB === b.length - common &&
          d.union === union &&
          d.jaccard === (union ? common / union : null),
      );
      comparison =
        '共同命中 ' +
        common +
        ' 个，第一路独有 ' +
        d.onlyA +
        ' 个，第二路独有 ' +
        d.onlyB +
        ' 个。';
    } else {
      requireData(r.mode === 'RANK');
      const changes = array(r.diff, 100).map((raw) => {
        const d = exact(raw, ['itemId', 'positionA', 'positionB', 'delta']);
        const a = integer(d.positionA, 1, 100),
          b = integer(d.positionB, 1, 100);
        requireData(a - b === d.delta);
        return { ref: id(d.itemId), a, b };
      });
      distinct(changes, (c) => c.ref);
      for (const [idx, side] of sides.entries()) {
        const sorted = [...changes].sort((x, y) => (idx ? x.b - y.b : x.a - y.a));
        requireData(
          sorted.every((x, i) => (idx ? x.b : x.a) === i + 1) &&
            side.items.every((x, i) => sorted[i]?.ref === x.ref),
        );
      }
      comparison =
        changes
          .filter((c) => c.a !== c.b)
          .map((c) => '#' + c.ref + ' 第 ' + c.a + ' → ' + c.b + ' 位')
          .join(' · ') || '两侧顺序一致';
    }
  } else requireData(r.diff === undefined);
  return {
    batchId: r.batchId,
    observedAt: timestamp(r.observedAt),
    sides,
    comparison,
    reasons: codes(r.reasons),
  };
}

export async function decision(
  identity: ExposureIdentity,
  operation: 'capabilities' | 'compare' | 'history',
  body: object,
  signal: AbortSignal,
) {
  await assertIdentity(identity, signal);
  const response = await http.post<unknown>(
    '/api/debug/decisions?mode=' + operation,
    body,
    exposureRequestOptions(identity, signal),
  );
  await assertIdentity(identity, signal);
  requireData(response.status === 200);
  return response.data;
}
