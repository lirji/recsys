import {
  array,
  bool,
  distinct,
  identifier,
  integer,
  object,
  oneOf,
  requireData,
  text,
  timestamp,
} from './contract';
import type { ExposureIdentity } from './exposure';
import { scopedGet } from './scoped';
import { features } from '../config/features';
import { ClientError } from './errors';
import { submitVersionCommand } from './versionCommands';

const actions = ['APPLY', 'CLEAR', 'ROLLBACK'] as const;
export type ExperimentAction = (typeof actions)[number];
export const experimentResource = { kind: 'experiment' } as const;

type Layer = { enabled: boolean; salt?: string; variants: Record<string, number> };
export type Snapshot = {
  staticEnabled: boolean;
  enabled: boolean;
  staticLayers: Record<string, Layer>;
  overrides: Record<string, boolean | number>;
};
export type Version = { version: string; snapshot: Snapshot };
export type CurrentVersion = Version & {
  guard?: {
    approval: string;
    target: string;
    mature: string;
    minimum: string;
    expiresAt: string;
    breached: boolean;
    passed: boolean;
  };
  allowedActions: ExperimentAction[];
  versions: { version: string; effectiveAt: number }[];
};

function entries(value: unknown, max: number) {
  const pairs = Object.entries(object(value));
  requireData(
    pairs.length <= max &&
      pairs.every(
        ([key]) => identifier(key) && !['constructor', 'prototype', '__proto__'].includes(key),
      ),
  );
  return pairs;
}

export function parseSnapshot(value: unknown): Snapshot {
  const row = object(value);
  const layers = entries(row.staticLayers, 64).map(([name, raw]) => {
    const layer = object(raw);
    const variants = Object.fromEntries(
      entries(layer.variants, 128).map(([key, weight]) => [key, integer(weight, 0, 100)]),
    );
    const salt = layer.salt == null || layer.salt === '' ? undefined : text(layer.salt, 128);
    return [name, { enabled: bool(layer.enabled), salt, variants }] as const;
  });
  // Snapshot 中的层和变体已经合入覆盖。只允许指向唯一字段且与生效值相符的覆盖，
  // 防止错误版本把另一个层的值带入清除确认或差异预览。
  const enabled = bool(row.enabled);
  const staticEnabled = bool(row.staticEnabled);
  const effective = new Map<string, boolean | number>([['enabled', enabled]]);
  for (const [name, layer] of layers) {
    effective.set(name + '.enabled', layer.enabled);
    for (const [variant, weight] of Object.entries(layer.variants)) {
      const key = name + '.' + variant + '.weight';
      requireData(!effective.has(key));
      effective.set(key, weight);
    }
  }
  const overrides = Object.fromEntries(
    entries(row.overrides, 1024).map(([key, value]) => {
      const field = effective.get(key);
      requireData(field !== undefined && (value === field || value === String(field)));
      return [key, field];
    }),
  );
  requireData(overrides.enabled !== undefined || enabled === staticEnabled);
  return { staticEnabled, enabled, staticLayers: Object.fromEntries(layers), overrides };
}

export function parseVersions(value: unknown): CurrentVersion {
  const row = object(value);
  const versions = distinct(
    array(row.versions, 200).map((raw) => {
      const item = object(raw);
      return { version: identifier(item.version), effectiveAt: timestamp(item.effectiveAt) };
    }),
    (item) => item.version,
  ).sort((a, b) => b.effectiveAt - a.effectiveAt);
  return {
    version: identifier(row.version),
    snapshot: parseSnapshot(row.snapshot),
    guard:
      row.guard == null
        ? undefined
        : ((g) => ({
            approval: identifier(g.approval),
            target: text(g.target, 64),
            mature: text(g.mature, 20),
            minimum: text(g.minimum, 20),
            expiresAt: text(g.expiresAt, 64),
            breached: bool(g.breached),
            passed: bool(g.passed),
          }))(object(row.guard)),
    allowedActions: distinct(
      array(row.allowedActions, actions.length).map((action) => oneOf(action, actions)),
      (a) => a,
    ),
    versions,
  };
}

export async function getVersions(identity: ExposureIdentity, signal: AbortSignal) {
  if (!features.experimentVersions) throw new ClientError('FORBIDDEN');
  return parseVersions(await scopedGet('/api/experiment/versions', identity, signal));
}

export async function getVersion(
  identity: ExposureIdentity,
  version: string,
  signal: AbortSignal,
): Promise<Version> {
  if (!features.experimentVersions) throw new ClientError('FORBIDDEN');
  const row = object(
    await scopedGet(
      '/api/experiment/versions/' + encodeURIComponent(identifier(version)),
      identity,
      signal,
    ),
  );
  requireData(row.version === version);
  return { version, snapshot: parseSnapshot(row.snapshot) };
}

export function parseExperimentContext(value: unknown, file: string) {
  const row = object(value);
  requireData(row.fileName === file);
  const fromMs = timestamp(row.fromMs),
    toMs = timestamp(row.toMs);
  requireData(fromMs < toMs);
  const segments = array(row.segments, 100)
    .map((raw) => {
      const item = object(raw);
      return {
        version: identifier(item.version),
        fromMs: timestamp(item.fromMs),
        toMs: timestamp(item.toMs),
        snapshot: parseSnapshot(item.snapshot),
      };
    })
    .sort((a, b) => a.fromMs - b.fromMs);
  let previous = fromMs;
  let gaps = 0;
  for (const segment of segments) {
    requireData(
      segment.fromMs >= previous && segment.fromMs < segment.toMs && segment.toMs <= toMs,
    );
    if (segment.fromMs > previous) gaps++;
    previous = segment.toMs;
  }
  if (previous < toMs) gaps++;
  return { fileName: file, runId: identifier(row.runId), fromMs, toMs, segments, gaps };
}

export async function getExperimentContext(
  identity: ExposureIdentity,
  name: string,
  signal: AbortSignal,
) {
  if (!features.experimentHistory || !/^ab-report-[^/\\]+\.csv$/.test(name))
    throw new ClientError('FORBIDDEN');
  return parseExperimentContext(
    await scopedGet('/api/console/report/experiment-context', identity, signal, { name }),
    name,
  );
}

export type Changes = {
  enabled?: boolean;
  layers: { layer: string; enabled?: boolean; weights: { variant: string; value: number }[] }[];
};
export type ChangeCommand =
  | { action: 'APPLY'; changes: Changes }
  | { action: 'CLEAR' }
  | { action: 'ROLLBACK'; targetVersion: string };

export function applyExperimentCommand(
  identity: ExposureIdentity,
  current: CurrentVersion,
  intent: ChangeCommand,
) {
  if (!current.allowedActions.includes(intent.action)) throw new ClientError('FORBIDDEN');
  if (intent.action === 'ROLLBACK') {
    requireData(
      intent.targetVersion !== current.version &&
        current.versions.some((v) => v.version === intent.targetVersion),
    );
  }
  if (intent.action === 'APPLY') {
    const { enabled, layers } = intent.changes;
    requireData(enabled !== undefined || layers.length > 0);
    if (enabled !== undefined) bool(enabled);
    for (const row of distinct(layers, (layer) => layer.layer)) {
      requireData(Object.prototype.hasOwnProperty.call(current.snapshot.staticLayers, row.layer));
      const layer = current.snapshot.staticLayers[row.layer];
      if (row.enabled !== undefined) bool(row.enabled);
      requireData(layer && (row.enabled !== undefined || row.weights.length > 0));
      for (const { variant, value } of distinct(row.weights, (item) => item.variant)) {
        requireData(Object.prototype.hasOwnProperty.call(layer.variants, variant));
        integer(value, 0, 100);
      }
    }
  }
  return submitVersionCommand(identity, experimentResource, {
    ...intent,
    expectedVersion: current.version,
  });
}
