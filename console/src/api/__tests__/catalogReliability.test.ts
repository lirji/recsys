import { beforeEach, expect, it, vi } from 'vitest';
import * as api from '../advertiser';
import { acknowledgeCatalog, recentCatalogWrites } from '../catalogWrites';
import { getCatalogCommand, parseCatalogCommand } from '../catalogCommands';
import { searchAds, searchAdvertisers } from '../catalogPages';
import { exposureEpoch, revokeExposureSession } from '../../exposure/identity';
import { resolveIdentity } from '../scoped';

const fake = vi.hoisted(() => ({
  get: vi.fn(),
  write: vi.fn(),
  remove: vi.fn(),
  token: vi.fn(),
  features: { catalogCommands: true, catalogWrites: true },
}));
vi.mock('../client', () => ({
  http: { get: fake.get, put: fake.write, post: fake.write, delete: fake.remove },
}));
vi.mock('../../auth/oidc', () => ({ resolveToken: fake.token }));
vi.mock('../../config/features', () => ({ features: fake.features }));
const owner = '1306381397547552769';
const command = '6e4f5d0e-534b-4dca-853f-cf221045b15c';
const echo = 'X-Catalog-Command-Id';
const scope = 'X-Catalog-Advertiser-Id';
const advertiser = {
  advertiserId: Number(owner),
  advertiserIdText: owner,
  name: '示例',
  status: 'active',
  dailyBudget: 100,
};
const ad = {
  ...advertiser,
  adId: 2,
  adIdText: '2',
  itemId: 1,
  creatives: [],
  bidwords: [],
  qualityScore: 1,
  title: '正文',
  optimizationType: 'CPC',
  hasEmbedding: true,
};
const input = { title: '待保存的改动' };
const word = { keyword: '关键字' };
const ready = { status: 200, data: { reliable: true, admission: true, strictHeaders: true } };
const signal = new AbortController().signal;
const empty = { items: [], nextCursor: null };
const summary = {
  steps: empty,
  events: empty,
  targets: { total: 0, completed: 0, paused: 0, conflicts: 0, cancelled: 0, pending: 0 },
};
const completed = {
  commandId: command,
  advertiserId: owner,
  state: 'COMPLETED',
  phase: 'COMPLETED',
  hasResult: true,
  summary,
};
beforeEach(() => {
  revokeExposureSession();
  vi.resetAllMocks();
  fake.features.catalogWrites = true;
  fake.token.mockResolvedValue('head.' + btoa(JSON.stringify({ sub: 'operator' })) + '.test');
  fake.get.mockResolvedValue(ready);
  fake.write.mockImplementation(async (_url, _body, opts) => ({
    data: { ...ad, creativeId: 3, id: 4 },
    headers: { [echo.toLowerCase()]: opts.headers[echo], [scope.toLowerCase()]: owner },
  }));
  fake.remove.mockImplementation(async (_url, opts) => ({
    data: { ok: true },
    headers: { [echo.toLowerCase()]: opts.headers[echo] },
  }));
});

it('无法冻结意图时原地拒绝，不查询能力也不尝试兼容写', async () => {
  vi.stubGlobal('structuredClone', undefined);
  try {
    await expect(api.createAd(owner, input)).rejects.toMatchObject({ code: 'CATALOG_NOT_READY' });
    expect(fake.get).not.toHaveBeenCalled();
    expect(fake.write).not.toHaveBeenCalled();
    expect(recentCatalogWrites()).toHaveLength(0);
  } finally {
    vi.unstubAllGlobals();
  }
});

it('14 种写按同一可靠协议校验，每次显式操作新编号，开户没有 owner 头', async () => {
  await api.createAdvertiser({ name: '测试' });
  await api.updateAdvertiser(owner, { name: '测试' });
  await api.createAd(owner, input);
  await api.updateAd('2', input, owner);
  await api.setAdStatus('2', 'active', owner);
  await api.reviewAd('2', 'reject', '理由', owner, '7');
  await api.submitReview('2', owner);
  await api.deleteAd('2', owner);
  await api.createCreative('2', input, owner);
  await api.updateCreative('3', input, owner, '2');
  await api.deleteCreative('3', owner);
  await api.createBidword('2', word, owner);
  await api.updateBidword('4', word, owner, '2');
  await api.deleteBidword('4', owner);
  const configs = [
    ...fake.write.mock.calls.map((c) => c[2]),
    ...fake.remove.mock.calls.map((c) => c[1]),
  ];
  expect(configs[0].headers[scope]).toBeUndefined();
  expect(configs.slice(1).every((c) => c.headers[scope] === owner)).toBe(true);
  expect(new Set(configs.map((c) => c.headers[echo])).size).toBe(14);
  expect(configs[5].params).toEqual({ decision: 'reject', reason: '理由', expectedVersion: '7' });
  expect(fake.get).toHaveBeenCalledTimes(14);
  expect(recentCatalogWrites().every((c) => c.state === 'confirmed')).toBe(true);
  expect(JSON.stringify(recentCatalogWrites())).not.toMatch(/理由|关键字|待保存/);
});

it('拒绝缺归属、未开启、旧服务、滥用准入标识，不能改用兼容通道', async () => {
  await expect(api.deleteAd('2')).rejects.toMatchObject({ code: 'ADVERTISER_RESPONSE_INVALID' });
  fake.get.mockResolvedValueOnce({ status: 200, data: { ...ready.data, admission: 1 } });
  await expect(api.deleteAd('2', owner)).rejects.toMatchObject({ code: 'CATALOG_NOT_READY' });
  fake.features.catalogWrites = false;
  await expect(api.deleteAd('2', owner)).rejects.toMatchObject({ code: 'CATALOG_NOT_READY' });
  expect(fake.get).toHaveBeenCalledTimes(1);
  expect(fake.remove).not.toHaveBeenCalled();
  expect(recentCatalogWrites()).toEqual([]);
});

it('同步互斥，准入期间编辑不会改变写入快照，同身份丢失回执只接受原号终态核对', async () => {
  const values = { ...input };
  fake.write.mockResolvedValueOnce({ data: ad, headers: { 'x-catalog-command-id': command } });
  const job = api.createAd(owner, values);
  values.title = '事后修改';
  await expect(api.deleteAd('2', owner)).rejects.toMatchObject({ code: 'CATALOG_CONFLICT' });
  await expect(job).rejects.toMatchObject({ code: 'CATALOG_RESULT_UNKNOWN' });
  expect(fake.write.mock.calls[0][1]).toEqual(input);
  const id = recentCatalogWrites()[0].id;
  const result = parseCatalogCommand({ ...completed, commandId: id }, id, owner);
  acknowledgeCatalog(undefined, result);
  acknowledgeCatalog(owner, { ...result, state: 'RUNNING' });
  acknowledgeCatalog(owner, { ...result, commandId: command });
  await expect(api.deleteAd('2', owner)).rejects.toMatchObject({ code: 'CATALOG_RESULT_UNKNOWN' });
  expect(fake.remove).not.toHaveBeenCalled();
  acknowledgeCatalog(owner, result);
  await api.deleteAd('2', owner);
  expect(fake.remove).toHaveBeenCalledTimes(1);
});

it('切换身份即使准入成功仍然零写，不接收已失效的响应', async () => {
  fake.get.mockImplementationOnce(async () => {
    revokeExposureSession();
    return ready;
  });
  await expect(api.createAd(owner, input)).rejects.toMatchObject({ code: 'ERR_CANCELED' });
  expect(fake.write).not.toHaveBeenCalled();
  fake.write.mockImplementationOnce(async () => {
    revokeExposureSession();
    return { data: ad, headers: {} };
  });
  await expect(api.createAd(owner, input)).rejects.toMatchObject({ code: 'ERR_CANCELED' });
  expect(recentCatalogWrites()).toEqual([]);
});

it('命令查询不展示其他归属、错号、非法游标或异常原文，过大 long 不能近似读取', async () => {
  const get = (row: unknown) => parseCatalogCommand(row, command, owner);
  expect(
    get({
      ...completed,
      summary: { ...summary, targets: { ...summary.targets, total: Number(owner) } },
    }).targets.total,
  ).toBeNull();
  for (const variant of [
    { advertiserId: '1' },
    { advertiserId: Number(owner) },
    { commandId: 'x' },
    { state: 'OK' },
    { errorType: 'Exception: secret' },
    { summary: { ...summary, steps: { ...empty, nextCursor: '2:x' } } },
  ])
    expect(() => get({ ...completed, ...variant })).toThrow();
  const identity = await resolveIdentity();
  await expect(getCatalogCommand(owner, '../', identity, signal)).rejects.toMatchObject({
    code: 'BAD_REQUEST',
  });
  expect(fake.get).not.toHaveBeenCalled();
  fake.get.mockResolvedValueOnce({ status: 200, data: completed });
  expect((await getCatalogCommand(undefined, command, identity, signal)).state).toBe('COMPLETED');
  expect(fake.get.mock.calls[0][0]).toBe('/api/advertiser/catalog-commands/' + command);
});

it('分页拒绝不完整长编号、乱序、重复、错归属和响应类型混淆', async () => {
  const identity = await resolveIdentity(exposureEpoch());
  const page = (items: unknown[]) =>
    fake.get.mockResolvedValueOnce({ status: 200, data: { items, nextCursor: null } });
  page([advertiser]);
  expect((await searchAdvertisers({}, identity, signal)).items[0].advertiserId).toBe(owner);
  for (const items of [
    [ad, ad],
    [ad, { ...ad, adId: 1, adIdText: '1' }],
    [{ ...ad, advertiserIdText: '5' }],
    [{ ...ad, adIdText: undefined }],
    [{ ...ad, qualityScore: '1' }],
  ]) {
    page(items);
    await expect(searchAds(owner)({}, identity, signal)).rejects.toMatchObject({
      code: 'ADVERTISER_RESPONSE_INVALID',
    });
  }
});
