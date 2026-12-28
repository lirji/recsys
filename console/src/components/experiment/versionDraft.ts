import type { Changes, Snapshot } from '../../api/experimentVersions';

export type FieldValue = boolean | number | null;
export type Draft = { version: string; fields: Map<string, FieldValue> };
export type Difference = { key: string; label: string; from?: FieldValue; to?: FieldValue };

function fieldsOf(snapshot: Snapshot) {
  const fields = new Map<string, FieldValue>([['', snapshot.enabled]]);
  for (const [layer, cfg] of Object.entries(snapshot.staticLayers)) {
    fields.set(layer, cfg.enabled);
    for (const [variant, value] of Object.entries(cfg.variants))
      fields.set(layer + '/' + variant, value);
  }
  return fields;
}

function label(key: string) {
  if (key === '#default') return '静态全局开关';
  if (key.startsWith('#')) return '覆盖 ' + key.slice(1);
  return !key ? '全局开关' : key.includes('/') ? key + ' 权重' : key + ' 开关';
}

export function draftPlan(snapshot: Snapshot, fields?: Draft['fields']) {
  const values = fieldsOf(snapshot);
  const changes: Changes = { layers: [] };
  const modified: Difference[] = [];
  const invalid: string[] = [];
  for (const [key, value] of fields ?? []) {
    const original = values.get(key);
    if (original === value) continue;
    const change = { key, label: label(key), from: original, to: value };
    modified.push(change);
    if (
      original === undefined ||
      value === null ||
      typeof original !== typeof value ||
      (typeof value === 'number' && (!Number.isInteger(value) || value < 0 || value > 100))
    ) {
      invalid.push(change.label);
      continue;
    }
    if (!key) {
      changes.enabled = value as boolean;
      continue;
    }
    const [layer, variant] = key.split('/');
    let diff = changes.layers.find((item) => item.layer === layer);
    if (!diff) {
      diff = { layer, weights: [] };
      changes.layers.push(diff);
    }
    if (typeof value === 'boolean') diff.enabled = value;
    else diff.weights.push({ variant, value });
  }
  return { modified, invalid, changes };
}

export function snapshotDiff(current: Snapshot, target: Snapshot) {
  const a = fieldsOf(current);
  const b = fieldsOf(target);
  // 两份快照的生效值即使相同，静态开关或覆盖来源也可能变化。
  a.set('#default', current.staticEnabled);
  b.set('#default', target.staticEnabled);
  for (const [key, value] of Object.entries(current.overrides)) a.set('#' + key, value);
  for (const [key, value] of Object.entries(target.overrides)) b.set('#' + key, value);
  const rows: Difference[] = [];
  for (const key of new Set([...a.keys(), ...b.keys()])) {
    if (a.get(key) !== b.get(key))
      rows.push({ key, label: label(key), from: a.get(key), to: b.get(key) });
  }
  const saltChanges = Object.keys(current.staticLayers).filter(
    (layer) =>
      target.staticLayers[layer] &&
      current.staticLayers[layer].salt !== target.staticLayers[layer].salt,
  );
  return { rows, saltChanges };
}
