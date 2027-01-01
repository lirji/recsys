import { advertiserId as exactId } from './advertiserIds';
import { ClientError } from './errors';
import type { ExposureIdentity } from './exposure';
import type { AdView } from './types';
import { scopedGet } from './scoped';
export type ReviewRow = {
  advertiserId: string;
  adId: string;
  version: string;
  title: string;
  status: string;
  reason: string | null;
  changedAt: string;
  history?: AdView['history'];
};
export async function reviewQueue(
  identity: ExposureIdentity,
  signal: AbortSignal,
  params: Record<string, string>,
) {
  const result = (await scopedGet('/api/advertiser/review-queue', identity, signal, params)) as {
    items: ReviewRow[];
    nextCursor: string | null;
  };
  if (
    !Array.isArray(result?.items) ||
    result.items.length > 10 ||
    result.items.some(
      (r) =>
        exactId(r.adId) !== r.adId ||
        exactId(r.advertiserId) !== r.advertiserId ||
        exactId(r.version) !== r.version ||
        (params.owner && params.owner !== r.advertiserId) ||
        (params.ad && params.ad !== r.adId) ||
        (params.status && params.status !== r.status) ||
        !['pending_review', 'approved', 'rejected'].includes(r.status) ||
        typeof r.title !== 'string' ||
        (r.reason !== null && typeof r.reason !== 'string') ||
        (r.history !== undefined &&
          (!Array.isArray(r.history) ||
            r.history.length > 5 ||
            r.history.some(
              (h) =>
                exactId(h.version) !== h.version ||
                !Number.isFinite(Date.parse(h.at)) ||
                typeof h.decision !== 'string' ||
                (h.reason != null && typeof h.reason !== 'string'),
            ))) ||
        !Number.isFinite(Date.parse(r.changedAt)),
    ) ||
    (result.nextCursor !== null && exactId(result.nextCursor) !== result.items.at(-1)?.adId)
  )
    throw new ClientError('ADVERTISER_RESPONSE_INVALID');
  return result;
}
