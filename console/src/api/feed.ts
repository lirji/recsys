import { readId } from './advertiserIds';
import { forwardObservation } from './observations';
import { ClientError } from './errors';
import { http } from './client';
import type { BlendedFeedResponse } from './types';

export async function getFeed(p: {
  q?: string;
  userId: number;
  size: number;
  scene?: string;
}): Promise<BlendedFeedResponse> {
  const { data } = await http.get<BlendedFeedResponse>('/api/feed', {
    params: { q: p.q || undefined, userId: p.userId, size: p.size, scene: p.scene || undefined },
  });
  if (
    !Number.isSafeInteger(p.userId) ||
    p.userId <= 0 ||
    data?.userId !== p.userId ||
    !Array.isArray(data.entries)
  )
    throw forwardObservation(data, new ClientError('CONSOLE_USER_DATA_UNAVAILABLE'));
  return forwardObservation(data, {
    ...data,
    entries: data.entries.map((e) => {
      const itemIdText =
        e.itemIdText === undefined && !Number.isSafeInteger(e.itemId)
          ? '不可核验'
          : readId(e.itemId, e.itemIdText, e.ad);
      const adIdText = e.ad
        ? e.adIdText === undefined && !Number.isSafeInteger(e.adId)
          ? '不可核验'
          : readId(e.adId, e.adIdText)
        : '0';
      return {
        ...e,
        itemIdText,
        adIdText,
        itemId: Number.isSafeInteger(e.itemId) ? e.itemId : NaN,
        adId: Number.isSafeInteger(e.adId) ? e.adId : NaN,
      };
    }),
  });
}
