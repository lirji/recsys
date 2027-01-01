import { ClientError } from './errors';
import { advertiserId } from './advertiserIds';
import { forwardObservation } from './observations';
import { http } from './client';
import type { SearchAdsResponse } from './types';

export async function getSearchAds(p: {
  q: string;
  userId: number;
  slots: number;
  scene: string;
}): Promise<SearchAdsResponse> {
  const { data } = await http.get<SearchAdsResponse>('/api/search-ads', {
    params: { q: p.q, userId: p.userId, slots: p.slots, scene: p.scene },
  });
  if (!Number.isSafeInteger(p.userId) || p.userId <= 0 || data?.userId !== p.userId || !Array.isArray(data.ads))
    throw forwardObservation(data, new ClientError('CONSOLE_USER_DATA_UNAVAILABLE'));
  return forwardObservation(data, {
    ...data,
    ads: data.ads.map((ad) => ({
      ...ad,
      adId: exact(ad.adId, ad.adIdText),
      advertiserId: exact(ad.advertiserId, ad.advertiserIdText),
      creativeId: exact(ad.creativeId, ad.creativeIdText, true),
    })),
  });
}

// 兼容只提供 long 的服务；没有可靠文本不能把 JS 舍入后的值回传。
function exact(id: number | string, text?: string, zero = false) {
  try {
    const value = advertiserId(text === undefined ? id : text, zero);
    if (
      text !== undefined &&
      (typeof id === 'string' || Number.isSafeInteger(id)) &&
      String(id) !== value
    )
      throw new ClientError('CONSOLE_USER_DATA_UNAVAILABLE');
    return value;
  } catch (error) {
    if(error instanceof ClientError && text!==undefined) throw error;
    return '';
  }
}

export async function postAdClick(p: {
  requestId: string;
  adId: number | string;
  userId: number;
}): Promise<void> {
  await http.post('/api/ad/click', null, { params: p });
}

export async function postAdConversion(p: {
  requestId: string;
  adId: number | string;
  userId: number;
}): Promise<void> {
  await http.post('/api/ad/conversion', null, { params: p });
}

export async function postAdOutcome(p: {
  eventId: string;
  advertiserId: number | string;
  userId: number;
  objective?: string;
  value?: number;
}): Promise<boolean> {
  const { data } = await http.post<boolean>('/api/ad/outcome', null, { params: p });
  return data;
}
