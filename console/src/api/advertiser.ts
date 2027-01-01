import { features } from '../config/features';
import { resolveIdentity } from './scoped';
import { catalogWrite } from './catalogWrites';
import { http } from './client';
import { ClientError, toApiError } from './errors';
import { exposureRequestOptions, type ExposureIdentity } from './exposure';
import { assertIdentity } from './scoped';
import {
  advertiserId as exactId,
  normalizeAdvertiser,
  normalizeAd,
  normalizeCreative,
  normalizeBidword,
  normalizeReport,
  type AdvertiserWire,
  type AdWire,
  type CreativeWire,
  type BidwordWire,
  type ReportWire,
} from './advertiserIds';
import type {
  AdvertiserPermissions,
  AdReportRow,
  AdUpsert,
  AdView,
  AdvertiserUpsert,
  AdvertiserView,
  BidwordUpsert,
  BidwordView,
  CreativeUpsert,
  CreativeView,
} from './types';

function match<T extends object>(row: T, expected: Partial<T>): T {
  for (const key of Object.keys(expected) as (keyof T)[]) {
    if (expected[key] !== undefined && row[key] !== expected[key])
      throw new ClientError('ADVERTISER_RESPONSE_INVALID');
  }
  return row;
}

function adResult(adId?: string, advertiserId?: string) {
  return (row: AdWire) => match(normalizeAd(row), { adId, advertiserId });
}

// ===== 广告主 =====
export async function listAdvertisers(): Promise<AdvertiserView[]> {
  const { data } = await http.get<AdvertiserWire[]>('/api/advertiser');
  return data.map(normalizeAdvertiser);
}
export async function getAdvertiser(id: string): Promise<AdvertiserView> {
  const { data } = await http.get<AdvertiserWire>(`/api/advertiser/${exactId(id)}`);
  const row = normalizeAdvertiser(data);
  if (row.advertiserId !== id) throw new ClientError('ADVERTISER_RESPONSE_INVALID');
  return row;
}
export async function createAdvertiser(req: AdvertiserUpsert): Promise<AdvertiserView> {
  return catalogWrite({
    action: '新建广告主',
    owner: null,
    method: 'post',
    path: '/api/advertiser',
    body: req,
    decode: normalizeAdvertiser,
  });
}
export async function updateAdvertiser(id: string, req: AdvertiserUpsert): Promise<AdvertiserView> {
  return catalogWrite({
    action: '更新广告主',
    owner: id,
    method: 'put',
    path: `/api/advertiser/${exactId(id)}`,
    body: req,
    decode: (row: AdvertiserWire) => match(normalizeAdvertiser(row), { advertiserId: id }),
  });
}
export async function advertiserReport(
  id: string,
  identity: ExposureIdentity,
  signal?: AbortSignal,
): Promise<AdReportRow[]> {
  const { data } = await http.get<ReportWire[]>(
    `/api/advertiser/${exactId(id)}/report`,
    exposureRequestOptions(identity, signal),
  );
  await assertIdentity(identity, signal);
  return data.map(normalizeReport);
}

// ===== 广告 =====
export async function listAds(advertiserId: string): Promise<AdView[]> {
  const { data } = await http.get<AdWire[]>(`/api/advertiser/${exactId(advertiserId)}/ad`);
  const rows = data.map(normalizeAd);
  if (rows.some((row) => row.advertiserId !== advertiserId))
    throw new ClientError('ADVERTISER_RESPONSE_INVALID');
  return rows;
}
export async function getAd(adId: string, signal = new AbortController().signal): Promise<AdView> {
  // 先取得版本再读详情；间隔内若有变化，旧版本只能被后端拒绝。
  const identity = features.adReviews ? await resolveIdentity() : null;
  let row: import('./reviews').ReviewRow | undefined;
  if (identity && (await getAdvertiserPermissions(undefined, signal)).reviewAds) {
    try {
      const { reviewQueue } = await import('./reviews');
      row = (await reviewQueue(identity, signal, { ad: adId })).items[0];
    } catch (error) {
      // 回退阶段保留单条读取，但不提供无版本审核。
      if (![404, 503].includes(toApiError(error).status ?? 0)) throw error;
    }
  }
  const { data } = await http.get<AdWire>(`/api/advertiser/ad/${exactId(adId)}`, { signal });
  const ad = normalizeAd(data);
  if (ad.adId !== adId) throw new ClientError('ADVERTISER_RESPONSE_INVALID');
  if (identity) await assertIdentity(identity, signal);
  if (row && row.advertiserId !== ad.advertiserId)
    throw new ClientError('ADVERTISER_RESPONSE_INVALID');
  return {
    ...ad,
    history: row?.history,
    reviewVersion: row?.status === ad.reviewStatus ? row?.version : undefined,
  };
}
export async function createAd(advertiserId: string, req: AdUpsert): Promise<AdView> {
  return catalogWrite({
    action: '新建广告',
    owner: advertiserId,
    method: 'post',
    path: `/api/advertiser/${exactId(advertiserId)}/ad`,
    body: adInput(req),
    decode: adResult(undefined, advertiserId),
  });
}
export async function updateAd(adId: string, req: AdUpsert, owner?: string): Promise<AdView> {
  return catalogWrite({
    action: '编辑广告',
    owner,
    method: 'put',
    path: `/api/advertiser/ad/${exactId(adId)}`,
    body: adInput(req),
    decode: adResult(adId, owner),
  });
}

/** 表单字符串在发送前再验证；省略/null 保持原语义，0 只允许清除定向。 */
function adInput(req: AdUpsert): AdUpsert {
  return {
    ...req,
    ...(req.itemId != null ? { itemId: exactId(req.itemId) } : {}),
    ...(req.audienceId != null && req.audienceId !== ''
      ? { audienceId: exactId(req.audienceId, true) }
      : req.audienceId === ''
        ? { audienceId: null }
        : {}),
  };
}
export async function setAdStatus(adId: string, status: string, owner?: string): Promise<AdView> {
  return catalogWrite({
    action: '变更广告状态',
    owner,
    method: 'put',
    path: `/api/advertiser/ad/${exactId(adId)}/status`,
    body: null,
    params: { status },
    decode: adResult(adId, owner),
  });
}
export async function reviewAd(
  adId: string,
  decision: 'approve' | 'reject',
  reason: string | undefined,
  owner: string,
  expectedVersion: string,
): Promise<AdView> {
  return catalogWrite({
    action: decision === 'approve' ? '审核通过' : '审核驳回',
    owner,
    method: 'post',
    path: `/api/advertiser/ad/${exactId(adId)}/review`,
    body: null,
    params: { decision, expectedVersion: exactId(expectedVersion), reason: reason || undefined },
    decode: adResult(adId, owner),
  });
}
export async function submitReview(adId: string, owner?: string): Promise<AdView> {
  return catalogWrite({
    action: '重新送审',
    owner,
    method: 'post',
    path: `/api/advertiser/ad/${exactId(adId)}/submit-review`,
    decode: adResult(adId, owner),
  });
}
export async function deleteAd(adId: string, owner?: string): Promise<void> {
  return catalogWrite({
    action: '删除广告',
    owner,
    method: 'delete',
    path: `/api/advertiser/ad/${exactId(adId)}`,
    decode: () => undefined,
  });
}

// ===== 创意 =====
export async function listCreatives(adId: string): Promise<CreativeView[]> {
  const { data } = await http.get<CreativeWire[]>(`/api/advertiser/ad/${exactId(adId)}/creative`);
  return data.map(normalizeCreative);
}

export async function createCreative(
  adId: string,
  req: CreativeUpsert,
  owner?: string,
): Promise<CreativeView> {
  return catalogWrite({
    action: '新建创意',
    owner,
    method: 'post',
    path: `/api/advertiser/ad/${exactId(adId)}/creative`,
    body: req,
    decode: (row: CreativeWire) => match(normalizeCreative(row), { adId }),
  });
}
export async function updateCreative(
  id: string,
  req: CreativeUpsert,
  owner?: string,
  adId?: string,
): Promise<CreativeView> {
  return catalogWrite({
    action: '编辑创意',
    owner,
    method: 'put',
    path: `/api/advertiser/creative/${exactId(id)}`,
    body: req,
    decode: (row: CreativeWire) => match(normalizeCreative(row), { creativeId: id, adId }),
  });
}
export async function deleteCreative(id: string, owner?: string): Promise<void> {
  return catalogWrite({
    action: '删除创意',
    owner,
    method: 'delete',
    path: `/api/advertiser/creative/${exactId(id)}`,
    decode: () => undefined,
  });
}

// ===== 竞价词 =====
export async function listBidwords(adId: string): Promise<BidwordView[]> {
  const { data } = await http.get<BidwordWire[]>(`/api/advertiser/ad/${exactId(adId)}/bidword`);
  return data.map(normalizeBidword);
}

export async function createBidword(
  adId: string,
  req: BidwordUpsert,
  owner?: string,
): Promise<BidwordView> {
  return catalogWrite({
    action: '新建竞价词',
    owner,
    method: 'post',
    path: `/api/advertiser/ad/${exactId(adId)}/bidword`,
    body: req,
    decode: (row: BidwordWire) => match(normalizeBidword(row), { adId }),
  });
}
export async function updateBidword(
  id: string,
  req: BidwordUpsert,
  owner?: string,
  adId?: string,
): Promise<BidwordView> {
  return catalogWrite({
    action: '编辑竞价词',
    owner,
    method: 'put',
    path: `/api/advertiser/bidword/${exactId(id)}`,
    body: req,
    decode: (row: BidwordWire) => match(normalizeBidword(row), { id: id, adId }),
  });
}
export async function deleteBidword(id: string, owner?: string): Promise<void> {
  return catalogWrite({
    action: '删除竞价词',
    owner,
    method: 'delete',
    path: `/api/advertiser/bidword/${exactId(id)}`,
    decode: () => undefined,
  });
}

/** 从后端读取当前作用域的有效权限，缺字段不能默认开放写入口。 */
export async function getAdvertiserPermissions(
  id?: string,
  signal?: AbortSignal,
): Promise<AdvertiserPermissions> {
  const path = id ? `/api/advertiser/${exactId(id)}/permissions` : '/api/advertiser/permissions';
  const { data } = await http.get<AdvertiserPermissions>(path, { signal });
  if (
    !data ||
    ['createAdvertiser', 'reviewAds', 'editAds', 'manageAdvertiser'].some(
      (key) => typeof data[key as keyof AdvertiserPermissions] !== 'boolean',
    )
  ) {
    throw new ClientError('ADVERTISER_RESPONSE_INVALID');
  }
  return data;
}
