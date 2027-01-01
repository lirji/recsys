import type { Page, Route } from '@playwright/test';
import { test, expect, screens } from './fixture';

const owner = '1306381397547552769';
const uuid = 'eeb53388-26c5-4a2a-b132-6ae3702a72a1';
const allow = { createAdvertiser: true, editAds: true, reviewAds: true, manageAdvertiser: true };
const ready = { reliable: true, admission: true, strictHeaders: true };
const adv = {
  advertiserId: Number(owner),
  advertiserIdText: owner,
  name: '春风文化',
  dailyBudget: 700,
  status: 'active',
  spentToday: 18,
  remainingBudget: 682,
};
const ad = (id = '7') => ({
  adId: Number(id),
  adIdText: id,
  advertiserId: Number(owner),
  advertiserIdText: owner,
  title: '周末专场 ' + id,
  itemId: 1,
  status: 'active',
  optimizationType: 'CPC',
  qualityScore: 1,
  reviewStatus: 'approved',
  hasEmbedding: false,
  creatives: [],
  bidwords: [],
});
const receipt = (commandId = uuid) => ({
  commandId,
  advertiserId: owner,
  state: 'COMPLETED',
  phase: 'COMPLETED',
  hasResult: true,
  errorType: null,
  summary: {
    targets: { total: 0, completed: 0, conflicts: 0, cancelled: 0, paused: 0, pending: 0 },
    steps: {
      items: [
        { shardId: 0, stepKey: 'k', stepId: 'PREPARE', state: 'APPLIED', round: 1, attempts: 1 },
      ],
      nextCursor: '0:k',
    },
    events: {
      items: [
        {
          shardId: 1,
          outboxId: 'evt',
          state: 'PAUSED',
          aggregateVersion: 3,
          round: 1,
          attempts: 5,
          errorType: 'ATTEMPTS_EXHAUSTED',
          brokerPartition: null,
          brokerOffset: null,
        },
      ],
      nextCursor: '1:evt',
    },
  },
});
const permissions = (page: Page) =>
  page.route('**/api/advertiser/**/permissions', (route) => route.fulfill({ json: allow }));
const lookup = (page: Page) => page.getByRole('button', { name: '查询目录命令' });
const submit = (page: Page) => page.getByRole('button', { name: '按原号查询' });
const next = (page: Page, area: string) =>
  page.getByRole('group', { name: area + '翻页' }).getByText('下一批');

test('命令和传播分别展示，双游标独立，末批为空或撤权不留旧摘要', async ({ page }) => {
  await permissions(page);
  await page.route(`**/advertiser/${owner}/ad/search**`, (r) =>
    r.fulfill({ json: { items: [ad()], nextCursor: null } }),
  );
  const calls: URLSearchParams[] = [];
  let denied = false;
  await page.route(`**/advertiser/${owner}/catalog-commands/${uuid}**`, (route) => {
    const params = new URL(route.request().url()).searchParams;
    calls.push(params);
    if (denied) return route.fulfill({ status: 403, json: { message: 'sensitive-raw' } });
    const data = receipt();
    const empty = { items: [], nextCursor: null };
    return route.fulfill({
      json: {
        ...data,
        summary: {
          ...data.summary,
          steps: params.has('afterStep') ? empty : data.summary.steps,
          events: params.has('afterEvent') ? empty : data.summary.events,
        },
      },
    });
  });
  await page.goto(`/advertiser/${owner}/ads`);
  await lookup(page).click();
  const input = page.getByLabel('原命令号（UUID）');
  await input.fill('abc');
  await expect(submit(page)).toBeDisabled();
  expect(calls).toHaveLength(0);
  await input.fill(uuid);
  await submit(page).click();
  await expect(page.getByText('命令已完成', { exact: true })).toBeVisible();
  await expect(page.getByText('已暂停', { exact: true })).toBeVisible();
  await screens(page, 'catalog-command');
  await next(page, '步骤').click();
  await expect(page.getByText('本批没有步骤')).toBeVisible();
  await next(page, '传播').click();
  await expect(page.getByText('本批没有传播记录')).toBeVisible();
  expect(calls.map((p) => [p.get('afterStep'), p.get('afterEvent'), p.get('limit')])).toEqual([
    [null, null, '10'],
    ['0:k', null, '10'],
    ['0:k', '1:evt', '10'],
  ]);
  await page.getByRole('group', { name: '步骤翻页' }).getByText('上一批').click();
  await expect(page.getByText('PREPARE', { exact: true })).toBeVisible();
  expect(calls[3].get('afterEvent')).toBe('1:evt');
  denied = true;
  await submit(page).click();
  await expect(page.getByText(/未查到或读取失败/)).toBeVisible();
  await expect(page.getByText('命令已完成', { exact: true })).toHaveCount(0);
  await expect(page.getByText('sensitive-raw')).toHaveCount(0);
});

test('旧版把目录入口识别成数字 ID 时不回退全量查询或旧写，保留原表单', async ({ page }) => {
  const mismatch = {
    status: 400,
    json: { code: 'VALIDATION_FAILED', message: 'private-id-details', fields: { id: 'long' } },
  };
  const legacy: string[] = [];
  let pageReady = false;
  let checks = 0;
  await page.route('**/api/advertiser/permissions', (r) => r.fulfill({ json: allow }));
  await page.route('**/api/advertiser', (r) => {
    legacy.push(r.request().method());
    return r.abort();
  });
  await page.route('**/api/advertiser/search**', (r) =>
    r.fulfill(pageReady ? { json: { items: [adv], nextCursor: null } } : mismatch),
  );
  await page.route('**/api/advertiser/catalog-capabilities', (r) => {
    checks++;
    return r.fulfill(mismatch);
  });

  await page.goto('/advertiser');
  const error = page.getByText(/VALIDATION_FAILED/);
  await expect(error).toBeVisible();
  await expect(page.getByText(/private-id-details/)).toHaveCount(0);
  expect(legacy).toEqual([]);

  // 模拟仅分页已上线。准入检查失败时尚未创建命令，更不能把开户请求发给兼容入口。
  pageReady = true;
  await page.getByRole('button', { name: /重\s*试/ }).click();
  await expect(page.getByText(adv.name, { exact: true })).toBeVisible();
  await expect(error).toHaveCount(0);
  await page.getByRole('button', { name: '新建广告主' }).click();
  const dialog = page.getByRole('dialog');
  await dialog.getByLabel('名称').fill('保留的草稿');
  await dialog.getByRole('button', { name: /确\s*定|OK/ }).click();
  await expect(error).toBeVisible();
  await expect(dialog.getByLabel('名称')).toHaveValue('保留的草稿');
  await expect(page.getByText(/private-id-details|已创建广告主|结果待核对/)).toHaveCount(0);
  expect(checks).toBe(1);
  expect(legacy).toEqual([]);
});

test('开户先验证严格准入，丢失回执只读原号且不换成广告主范围', async ({ page }) => {
  let checks = 0;
  let id = '';
  let writes = 0;
  await page.route('**/api/advertiser/permissions', (route) => route.fulfill({ json: allow }));
  await page.route('**/api/advertiser/search**', (route) =>
    route.fulfill({ json: { items: [adv], nextCursor: null } }),
  );
  await page.route('**/api/advertiser/catalog-capabilities', (r) =>
    r.fulfill({ json: { ...ready, strictHeaders: ++checks > 1 } }),
  );
  await page.route('**/api/advertiser', async (r) => {
    expect(r.request().method()).toBe('POST');
    id = r.request().headers()['x-catalog-command-id'];
    expect(id).toMatch(/^[a-f0-9-]{36}$/);
    expect(r.request().headers()['x-catalog-advertiser-id']).toBeUndefined();
    expect(r.request().postDataJSON().name).toBe('星河');
    writes++;
    return r.abort('timedout');
  });
  await page.route('**/api/advertiser/catalog-commands/**', (r) => {
    expect(new URL(r.request().url()).pathname).toBe('/api/advertiser/catalog-commands/' + id);
    return r.fulfill({ json: receipt(id) });
  });
  await page.goto('/advertiser');
  const create = page.getByRole('button', { name: '新建广告主' });
  await create.click();
  const dialog = page.getByRole('dialog');
  await dialog.getByLabel('名称').fill('星河');
  const confirm = dialog.getByRole('button', { name: /确\s*定|OK/ });
  await confirm.click();
  await expect(page.getByText(/CATALOG_NOT_READY/)).toBeVisible();
  expect(writes).toBe(0);
  await confirm.click();
  await expect(page.getByText(/结果待核对/)).toBeVisible();
  await expect(confirm).toBeDisabled();
  await dialog.getByRole('button', { name: /取\s*消|Cancel/ }).click();
  await expect(create).toBeDisabled();
  await page.getByRole('button', { name: '查询开户命令' }).click();
  await expect(page.getByLabel('原命令号（UUID）')).toHaveValue(id);
  await submit(page).click();
  await page.getByText('已核对结果，刷新业务数据').click();
  await page.keyboard.press('Escape');
  await expect(create).toBeEnabled();
  await page.route('**/api/advertiser/catalog-commands?*', (r) =>
    r.fulfill({
      json: {
        items: [
          {
            commandId: id,
            action: 'ROOT_CREATE',
            state: 'COMPLETED',
            createdAt: new Date().toISOString(),
          },
        ],
      },
    }),
  );
  await page.reload();
  await page.getByRole('button', { name: '查询开户命令' }).click();
  await page.getByText('查询本人近期命令').click();
  await page.getByText('选择原号').click();
  await expect(page.getByLabel('原命令号（UUID）')).toHaveValue(id);
  await submit(page).click();
  await expect(page.getByText('命令已完成')).toBeVisible();
  expect([checks, writes]).toEqual([2, 1]);
});

test('广告服务端筛选和分页保持精确归属，删除末条回到前批且能查删除命令', async ({ page }) => {
  await permissions(page);
  await page.route('**/api/advertiser/review-queue?ad=9', (r) =>
    r.fulfill({ json: { items: [], nextCursor: null } }),
  );
  const cursors: (string | null)[] = [];
  let deleted = false;
  let command = '';
  await page.route(`**/api/advertiser/${owner}/ad/search**`, (r) => {
    const p = new URL(r.request().url()).searchParams;
    expect(p.get('limit')).toBe('10');
    expect(p.get('q')).toBe('专场');
    expect(p.get('review')).toBe('approved');
    cursors.push(p.get('cursor'));
    return r.fulfill({
      json: p.has('cursor')
        ? { items: deleted ? [] : [ad('9')], nextCursor: null }
        : { items: [ad()], nextCursor: deleted ? null : 'next.A' },
    });
  });
  await page.route('**/api/advertiser/catalog-capabilities', (r) => r.fulfill({ json: ready }));
  await page.route('**/api/advertiser/ad/9', (r) => {
    if (r.request().method() === 'GET') return r.fulfill({ json: ad('9') });
    expect(r.request().method()).toBe('DELETE');
    expect(r.request().headers()['x-catalog-advertiser-id']).toBe(owner);
    command = r.request().headers()['x-catalog-command-id'];
    expect(command).toBeTruthy();
    deleted = true;
    return r.fulfill({
      headers: { 'X-Catalog-Command-Id': command, 'X-Catalog-Advertiser-Id': owner },
      json: { ok: true, adId: 9 },
    });
  });
  await page.route('**/api/advertiser/ad/9/*', (r: Route) => r.fulfill({ json: [] }));
  await page.goto(`/advertiser/${owner}/ads?q=专场&review=approved`);
  await next(page, '目录').click();
  await expect(page.getByText('周末专场 9')).toBeVisible();
  expect(page.url()).not.toContain('next.A');
  await screens(page, 'catalog-page');
  await page.getByText('周末专场 9').click();
  await page.getByRole('button', { name: /^删\s*除$/ }).click();
  await page.getByRole('button', { name: /确\s*定|OK/ }).click();
  await expect(page.getByText('周末专场 7')).toBeVisible();
  expect(cursors).toEqual([null, 'next.A', 'next.A', null]);
  await lookup(page).click();
  await expect(page.getByLabel('原命令号（UUID）')).toHaveValue(command);
});

test('游标冲突只能回首批，改筛选不重用旧游标', async ({ page }) => {
  await permissions(page);
  const searches: URLSearchParams[] = [];
  await page.route(`**/api/advertiser/${owner}/ad/search**`, (r) => {
    const p = new URL(r.request().url()).searchParams;
    searches.push(p);
    return p.has('cursor')
      ? r.fulfill({ status: 409, json: { code: 'CONFLICT' } })
      : r.fulfill({ json: { items: [ad()], nextCursor: 'stale' } });
  });
  await page.goto(`/advertiser/${owner}/ads`);
  await next(page, '目录').click();
  await page.getByText('回到首批').click();
  await expect(page.getByText('周末专场 7')).toBeVisible();
  await page.getByLabel('查找记录').fill('周末');
  await expect.poll(() => searches[searches.length - 1].get('q')).toBe('周末');
  expect(searches[searches.length - 1].has('cursor')).toBeFalsy();
});
