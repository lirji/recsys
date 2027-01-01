import { test, expect, screens } from '../e2e-extensions/fixture';
import { readFile } from 'node:fs/promises';
test.beforeEach(async ({ page }) => {
  await page.route('**/api/user/1/permissions', (r) =>
    r.fulfill({ json: { userId: '1', report: false } }),
  );
});
const word = '<img onerror=x>';
const result = {
  userId: 1,
  scene: 'feed',
  traceId: 'private-id',
  items: [
    { itemId: 101, score: 1, recallFrom: ['HOT'], reason: '样本', exposureId: 'private-exposure' },
  ],
  explain: {
    stages: [],
    channelRecall: [],
    channelContribution: [],
    scores: {},
    execution: {
      version: 'v7',
      assigned: 'rank:A',
      effective: 'rank:model',
      requested: 'onnx',
      served: 'rule',
      reason: 'not_ready',
      terms: [word],
    },
  },
};

test('解析到搜索草稿只显式运行一次，安全高亮、导出和返回复用快照', async ({ page }) => {
  let count = 0;
  await page.route('**/api/query/parse?*', (r) =>
    r.fulfill({
      json: {
        raw: word,
        normalized: word,
        terms: [{ term: word, weight: 1 }],
        intents: [],
        rewrites: [word],
        evidence: { sources: ['normalized'], vectorMicros: null, vectorState: 'disabled' },
      },
    }),
  );
  await page.route('**/api/search?*', (r) => {
    count++;
    expect(new URL(r.request().url()).searchParams.get('q')).toBe(word);
    return r.fulfill({ json: { ...result, scene: 'search' } });
  });
  await page.route('**/api/console/items?*', (r) =>
    r.fulfill({ json: [{ itemId: 101, title: word + ' 推荐' }] }),
  );
  await page.goto('/query?q=' + encodeURIComponent(word));
  await expect(page.getByText(/未知 · disabled/)).toBeVisible();
  await screens(page, 'query');
  await page.getByText('带入搜索草稿').click();
  const run = page.getByRole('button', { name: /^搜\s*索$/ }).first();
  await expect(run).toBeVisible();
  expect(count).toBe(0);
  await run.click();
  await expect(page.locator('mark')).toHaveText(word);
  await expect(page.locator('img[onerror]')).toHaveCount(0);
  await screens(page, 'search');
  const [download] = await Promise.all([
    page.waitForEvent('download'),
    page.getByText('导出脱敏快照').click(),
  ]);
  expect(JSON.parse(await readFile(await download.path(), 'utf8'))).toEqual([
    { position: 1, itemId: '101', score: 1 },
  ]);
  await page.getByText('在 Query 理解中查看').click();
  await page.getByText('带入搜索草稿').waitFor();
  await page.goBack();
  await expect(page.locator('mark')).toHaveText(word);
  expect(count).toBe(1);
});
test('实际回退、一侧失败及混排降级不丢自然结果', async ({ page }) => {
  await page.route('**/api/recommend?*', (r) =>
    new URL(r.request().url()).searchParams.get('rankStrategy') === 'din'
      ? r.fulfill({ status: 503, json: {} })
      : r.fulfill({ json: result }),
  );
  await page.route('**/api/console/items?*', (r) =>
    r.fulfill({ json: [{ itemId: 101, title: '星河' }] }),
  );
  await page.goto('/recommend');
  await page.getByText(/实际采用 rule/).waitFor();
  await screens(page, 'recommend');
  await page.goto('/strategy-lab');
  await page.getByText(/A 侧 · #101/).waitFor();
  await expect(page.getByText(/名次升降/)).toHaveCount(0);
  await screens(page, 'strategy');
  await page.route('**/api/feed?*', (r) =>
    r.fulfill({
      json: {
        userId: 1,
        mix: { state: 'unavailable', titles: {} },
        entries: [{ ...result.items[0], ad: false, position: 1, adId: 0 }],
      },
    }),
  );
  await page.goto('/feed');
  await page.getByText('拉取混排 Feed').click();
  await page.getByText(/广告服务降级/).waitFor();
  await page.getByText('星河').waitFor();
  await screens(page, 'feed');
});
test('原始召回集合缺失不展示交集', async ({ page }) => {
  await page.route('**/api/debug/decisions?mode=recall', (r) =>
    r.fulfill({
      json: {
        batch: crypto.randomUUID(),
        generation: crypto.randomUUID(),
        seeds: 1,
        i2i: { status: 'OK', raw: 3, micros: 42, items: ['101', '102'] },
        swing: { status: 'TIMEOUT', items: [] },
      },
    }),
  );
  await page.goto('/recall-lab');
  await page.getByText('对照两路召回').click();
  await page.getByText(/候选不完整/).waitFor();
  await expect(page.getByText(/共同命中/)).toHaveCount(0);
  await screens(page, 'recall');
});
test('审批与原始分母分别呈现', async ({ page }) => {
  await page.route('**/api/experiment/versions', (r) =>
    r.fulfill({
      json: {
        version: 'v2',
        snapshot: {
          enabled: true,
          staticEnabled: true,
          staticLayers: { rank: { enabled: true, variants: { A: 75, B: 25 } } },
          overrides: {},
        },
        guard: {
          target: 'a'.repeat(64),
          approval: 'LAB',
          mature: '4',
          minimum: '8',
          expiresAt: '2027-01-02T00:00:00Z',
          passed: false,
          breached: true,
        },
        allowedActions: [],
        versions: [],
      },
    }),
  );
  await page.goto('/experiment');
  await page.getByText(/触发停止/).waitFor();
  await screens(page, 'experiment');
  const fileName = 'ab-report-20261019.csv';
  await page.route('**/api/console/report/index', (r) =>
    r.fulfill({ json: [{ fileName, modifiedAt: 10, timestamp: '20261019' }] }),
  );
  await page.route('**/api/console/report/file?*', (r) =>
    r.fulfill({
      json: {
        fileName,
        columns:
          'bucket impressions clicks ctr ctr_ci_low ctr_ci_high users lift_vs_base p_value significant'.split(
            ' ',
          ),
        rows: [['rank:A', '100', '25', '0.25', '0.1', '0.3', '20', '', '1', 'false']],
      },
    }),
  );
  await page.route('**/api/console/operations/experiment-series?*', (r) =>
    r.fulfill({
      json: [
        {
          date: '2026-10-19',
          version: 'v2',
          bucket: 'rank:A',
          assigned: '12',
          served: '10',
          visible: '8',
          mature: '4',
          clicked: '1',
          strategy: 'rule',
          guard: '停止',
        },
      ],
    }),
  );
  await page.goto('/bucket-board?file=' + fileName);
  await page.getByText('周期趋势 · 原始分母').waitFor();
  await screens(page, 'bucket');
});
for (const path of ['strategies', 'search-ops', 'recommendation-quality'])
  test(path + ' 空批次、失败与撤权', async ({ page }) => {
    let status = 200;
    await page.route('**/api/console/operations/samples?*', (r) => r.fulfill({ status, json: [] }));
    await page.goto('/' + path);
    await page.getByText('暂无授权批次').waitFor();
    for (status of [503, 403]) {
      await page.reload();
      await expect(page.locator('.op-page .ant-alert-error')).toBeVisible();
      await expect(page.getByText('冻结样本预览')).toHaveCount(0);
    }
  });
