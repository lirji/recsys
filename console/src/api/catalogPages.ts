import {
  advertiserId,
  normalizeAd,
  normalizeAdvertiser,
  type AdWire,
  type AdvertiserWire,
} from './advertiserIds';
import { array, cursor, distinct, finite, object, requireData } from './contract';
import type { ExposureIdentity } from './exposure';
import { scopedGet } from './scoped';
import { ClientError } from './errors';
import type { AdvertiserView, AdView } from './types';

export interface CatalogFilter {
  q?: string;
  status?: string;
  review?: string;
  cursor?: string;
}
export type ReadPage<T> = (
  filter: CatalogFilter,
  identity: ExposureIdentity,
  signal: AbortSignal,
) => Promise<{ items: T[]; nextCursor: string | null }>;

async function readPage<T extends AdvertiserView | AdView>(
  path: string,
  filter: CatalogFilter,
  identity: ExposureIdentity,
  signal: AbortSignal,
  parse: (wire: unknown) => T,
) {
  const data = await scopedGet(path, identity, signal, { ...filter, limit: 10 });
  try {
    const row = object(data);
    const items = array(row.items, 10).map(parse);
    const key = (item: T) => ('adId' in item ? item.adId : item.advertiserId);
    distinct(items, key);
    items.forEach((item, i) => {
      if (i > 0) requireData(BigInt(key(items[i - 1])) < BigInt(key(item)));
      requireData(
        typeof item.status === 'string' && (!filter.status || item.status === filter.status),
      );
      const name = 'adId' in item ? item.title : item.name;
      requireData(typeof name === 'string' && name.length <= 1024);
    });
    return { items, nextCursor: cursor(row.nextCursor) };
  } catch {
    throw new ClientError('ADVERTISER_RESPONSE_INVALID');
  }
}

export const searchAdvertisers: ReadPage<AdvertiserView> = (filter, identity, signal) =>
  readPage('/api/advertiser/search', filter, identity, signal, (value) => {
    const wire = object(value);
    requireData(typeof wire.advertiserIdText === 'string');
    finite(wire.dailyBudget);
    return normalizeAdvertiser(wire as unknown as AdvertiserWire);
  });

export const searchAds =
  (owner: string): ReadPage<AdView> =>
  (filter, identity, signal) =>
    readPage(
      `/api/advertiser/${advertiserId(owner)}/ad/search`,
      filter,
      identity,
      signal,
      (value) => {
        const wire = object(value);
        requireData(typeof wire.adIdText === 'string' && wire.advertiserIdText === owner);
        finite(wire.qualityScore);
        requireData(
          typeof wire.optimizationType === 'string' && typeof wire.hasEmbedding === 'boolean',
        );
        const result = normalizeAd(wire as unknown as AdWire);
        requireData(
          result.advertiserId === owner &&
            (result.reviewStatus == null || typeof result.reviewStatus === 'string'),
        );
        if (filter.review) {
          const review = ['approved', 'rejected', 'pending_review'].includes(
            result.reviewStatus ?? '',
          )
            ? result.reviewStatus
            : 'unknown';
          requireData(filter.review === review);
        }
        return result;
      },
    );
