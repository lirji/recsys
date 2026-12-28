import { features } from '../config/features';
import { array, distinct, integer, object, oneOf, requireData, text, timestamp } from './contract';
import { ClientError } from './errors';
import { bucketNames, metricNames, resultNames, type ExperienceSample } from './experience';
import type { ExposureIdentity } from './exposure';
import { knownExperienceTemplate } from './nav';
import { scopedGet } from './scoped';
import { windows } from './series';

export type ExperienceRow = ExperienceSample & { count: number; build: string };
export function experienceKey(row: Omit<ExperienceRow, 'count'>) {
  return [
    row.routeTemplate,
    row.build,
    row.metric,
    row.valueBucket,
    row.resultClass,
    row.deviceClass,
  ].join('|');
}
export function aggregate(samples: ExperienceSample[]) {
  const groups = new Map<string, ExperienceRow>();
  for (const sample of samples) {
    const row = { ...sample, build: features.buildId || '本地构建', count: 0 };
    const key = experienceKey(row);
    const group = groups.get(key) ?? row;
    group.count++;
    groups.set(key, group);
  }
  return [...groups.values()];
}

function key<T extends object>(value: unknown, labels: T): keyof T {
  requireData(typeof value === 'string' && Object.prototype.hasOwnProperty.call(labels, value));
  return value as keyof T;
}
function parseRow(raw: unknown): ExperienceRow {
  const row = object(raw);
  const build = text(row.build, 48);
  const routeTemplate = text(row.routeTemplate);
  requireData(/^[a-zA-Z0-9][a-zA-Z0-9_.-]*$/.test(build) && knownExperienceTemplate(routeTemplate));
  const metric = key(row.metric, metricNames);
  const resultClass = key(row.resultClass, resultNames);
  const valueBucket = key(row.valueBucket, bucketNames);
  const deviceClass = oneOf(row.deviceClass, ['mobile', 'desktop']);
  const count = integer(row.count, 1);
  if (metric === 'renderError') requireData(valueBucket === 'error' && resultClass === 'render');
  else {
    requireData(valueBucket !== 'error' && (metric === 'CLS') === valueBucket.startsWith('cls'));
    requireData(
      metric === 'http' || metric === 'firstRead' ? resultClass !== 'render' : resultClass === 'ok',
    );
  }
  return { build, routeTemplate, metric, resultClass, valueBucket, deviceClass, count };
}
export function parseSummary(raw: unknown, range: keyof typeof windows) {
  const data = object(raw);
  const fromMs = timestamp(data.fromMs);
  const toMs = timestamp(data.toMs);
  requireData(toMs - fromMs === windows[range]);
  const rows = distinct(array(data.rows, 500).map(parseRow), experienceKey);
  requireData(Number.isSafeInteger(rows.reduce((sum, row) => sum + row.count, 0)));
  return { fromMs, toMs, rows };
}
export async function getExperienceSummary(
  range: keyof typeof windows,
  identity: ExposureIdentity,
  signal: AbortSignal,
) {
  if (!features.experienceRead || !Object.prototype.hasOwnProperty.call(windows, range))
    throw new ClientError('BAD_REQUEST');
  const data = await scopedGet('/api/console/experience/summary', identity, signal, {
    window: range,
  });
  return parseSummary(data, range);
}
