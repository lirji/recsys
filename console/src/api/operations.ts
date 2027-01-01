import { http } from './client';
import { assertIdentity, scopedGet } from './scoped';
import { exposureRequestOptions, type ExposureIdentity } from './exposure';
import { requireData } from './contract';

export type Domain = 'strategies' | 'search-rules';
export type Sample = { scene: string; batch: string; time: string };
export type Config = Record<string, string>;
export type Version = { version: string; config: Config; time: string; batch: string };
export type Receipt = {
  state: string;
  version: string;
  commandId: string;
  resourceId: string;
  domain: string;
};
export type State = Sample & {
  adoptedVersion: string;
  execution: Output;
  config: Config;
  versions: Version[];
  recent: Receipt[];
  size: number;
  writable: boolean;
  dictionary?: string[];
  terms?: { word: string; clicked: string; completed: string; zero: string; timeouts: string }[];
};
export type Output = { ids: string[]; metrics: Record<string, number>; parsed: string };
export type Preview = {
  before: Output;
  after: Output;
  proof: string;
  version: string;
  batch: string;
};
export const base = '/api/console/operations/';
export async function inspect(
  identity: ExposureIdentity,
  domain: Domain,
  sample: Sample,
  signal: AbortSignal,
) {
  const data = (await scopedGet(base + domain, identity, signal, {
    scene: sample.scene,
    batch: sample.batch,
  })) as State;
  requireData(
    data.batch === sample.batch &&
      data.scene === sample.scene &&
      Array.isArray(data.versions) &&
      Array.isArray(data.recent),
  );
  return data;
}
export async function execute(
  identity: ExposureIdentity,
  domain: Domain,
  payload: object,
  id?: string,
) {
  await assertIdentity(identity);
  const options = exposureRequestOptions(identity);
  const response = id
    ? await http.put(base + domain + '/commands/' + id, payload, options)
    : await http.post(base + domain + '/preview', payload, options);
  await assertIdentity(identity);
  requireData(response.status === 200);
  return response.data as unknown;
}
export function validatePreview(p: Preview, batch: string, version: string) {
  requireData(p.batch === batch && p.version === version && /^[0-9a-f]{64}$/.test(p.proof));
  for (const side of [p.before, p.after])
    requireData(
      Array.isArray(side.ids) &&
        side.ids.length <= 3 &&
        new Set(side.ids).size === side.ids.length &&
        side.ids.every((id) => typeof id === 'string' && /^[1-9]\d*$/.test(id)) &&
        Object.values(side.metrics).every(Number.isFinite),
    );
  return p;
}
