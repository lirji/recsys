import { test, expect, screens } from './fixture';
const paths = ['/recommend', '/search', '/feed', '/search-ads', '/strategy-lab', '/recall-lab'];
const revision = 'a'.repeat(64),
  batchId = 'f6f47397-91da-449e-b6d4-41282e7250a1';
const options = paths.map((path, i) => ({
  mode: ['NATURAL', 'NATURAL', 'FEED', 'ADS', 'RANK', 'RECALL'][i],
  scene: path.startsWith('/search') ? 'search' : 'feed',
  fixtureRef: i === 3 ? 'auction-a' : 'catalog-a',
  ranks: i === 4 ? ['v1', 'onnx'] : [0, 1].includes(i) ? ['v1'] : [],
  reranks:
    i === 4 ? ['none', 'diversity', 'mmr', 'dpp'] : [0, 1].includes(i) ? ['none', 'diversity'] : [],
  channels: i === 5 ? ['I2I', 'SWING'] : [],
  scenarioRefs: i === 2 ? ['positions-only'] : i === 3 ? ['single-cpc'] : [],
}));

test('六页刷新与返回只查能力，双击只试算一次，回看失效不重算', async ({ page }) => {
  const commands: string[] = [];
  const errors: number[] = [];
  await page.route('**/api/debug/decisions?mode=*', (route) => {
    const req = route.request(),
      query = new URL(req.url()).search;
    expect(req.method()).toBe('POST');
    const body = req.postDataJSON();
    if (query === '?mode=capabilities') {
      expect(body).toEqual({});
      return route.fulfill({ json: { revision, options } });
    }
    commands.push(query);
    if (query === '?mode=history') {
      expect(body).toEqual({ batchId });
      return route.fulfill({ status: 404, json: { code: 'NOT_FOUND' } });
    }
    expect(query).toBe('?mode=compare');
    expect(body).toEqual({
      revision,
      mode: 'RECALL',
      fixtureRef: 'catalog-a',
      scene: 'feed',
      size: 3,
      sides: [{ channel: 'I2I' }, { channel: 'SWING' }],
    });
    const error = errors.shift();
    if (error)
      return route.fulfill({
        status: error,
        json: { code: error === 409 ? 'CONFLICT' : 'FORBIDDEN' },
      });
    return route.fulfill({
      json: {
        batchId,
        mode: 'RECALL',
        revision,
        observedAt: 1735700000000,
        inputDigest: revision,
        comparable: true,
        reasons: ['SYNTHETIC'],
        diff: { intersection: 2, onlyA: 1, onlyB: 1, union: 4, jaccard: 0.5 },
        sides: ['I2I', 'SWING'].map((name, i) => ({
          requested: name,
          served: name,
          status: 'OK',
          inputDigest: revision,
          artifact: revision,
          stages: [{ name: 'RECALL', elapsedMs: 0.1 }],
          items: (i ? ['9', '7', '4'] : ['7', '9', '3']).map((itemId, j) => ({
            itemId,
            position: j + 1,
          })),
        })),
      },
    });
  });
  for (const path of paths) {
    await page.goto(path + '?userId=99&q=ignored');
    await expect(page.getByText('合成样本', { exact: true })).toBeVisible();
  }
  await page.goBack();
  await expect(page.getByText('排序策略对照', { exact: true })).toBeVisible();
  await page.goForward();
  await page.reload();
  const run = page.getByRole('button', { name: '对照两种方案' });
  await expect(run).toBeDisabled();
  expect(commands).toEqual([]);
  async function choose() {
    await page.getByRole('combobox', { name: '选择样本' }).click();
    await page.getByText('catalog-a', { exact: true }).last().click();
  }
  await choose();
  await run.dblclick();
  await expect(page.getByText(/共同命中 2 个/)).toBeVisible();
  expect(commands).toEqual(['?mode=compare']);
  expect(page.url()).not.toContain('catalog-a');
  expect(await page.evaluate(() => JSON.stringify([localStorage, sessionStorage]))).not.toContain(
    batchId,
  );
  await screens(page, 'diagnostic-recall');
  await page.getByRole('button', { name: /回看批次/ }).click();
  await expect(page.getByText('历史已不可用')).toBeVisible();
  await expect(page.getByText(/共同命中/)).toHaveCount(0);
  errors.push(409, 403);
  await run.click();
  await expect(page.getByText(/授权清单已更新/)).toBeVisible();
  await expect(run).toBeDisabled();
  await choose();
  await run.click();
  await expect(page.getByText(/当前身份无权查看/)).toBeVisible();
  expect(commands).toEqual(['?mode=compare', '?mode=history', '?mode=compare', '?mode=compare']);
});

test.describe('普通用户', () => {
  test.use({ role: 'USER' });
  test('所有诊断深链都在挂载前拒绝', async ({ page }) => {
    for (const path of paths) {
      await page.goto(path);
      await expect(page.getByText('没有访问权限', { exact: true })).toBeVisible();
      await expect(page.getByText('合成样本')).toHaveCount(0);
    }
  });
});

test('排序对照只改一个维度，模型超时保留规则结果且不显示差值', async ({ page }) => {
  let compares = 0;
  await page.route('**/api/debug/decisions?mode=*', (route) => {
    if (route.request().url().endsWith('mode=capabilities'))
      return route.fulfill({ json: { revision, options } });
    compares++;
    expect(route.request().postDataJSON().sides).toEqual([
      { rank: 'v1', rerank: 'none' },
      { rank: 'onnx', rerank: 'none' },
    ]);
    return route.fulfill({
      json: {
        batchId,
        revision,
        mode: 'RANK',
        observedAt: 1735700000000,
        inputDigest: revision,
        preRankDigest: revision,
        comparable: false,
        reasons: ['SYNTHETIC'],
        sides: [
          {
            requested: 'v1/none',
            served: 'v1/none',
            status: 'OK',
            inputDigest: revision,
            stages: [{ name: 'RANK', elapsedMs: 0.3 }],
            items: [{ itemId: '7', position: 1 }],
          },
          {
            requested: 'onnx/none',
            served: 'none',
            status: 'TIMEOUT',
            reason: 'DEADLINE',
            inputDigest: revision,
            stages: [{ name: 'COMPUTE', elapsedMs: 500 }],
            items: [],
          },
        ],
      },
    });
  });
  await page.goto('/strategy-lab');
  await page.getByRole('combobox', { name: '选择样本' }).click();
  await page.getByText('catalog-a', { exact: true }).last().click();
  const second = page.getByRole('combobox', { name: '方案 2' });
  await second.press('Enter');
  await page.getByText('ONNX 排序 + 类目打散', { exact: true }).last().click();
  const run = page.getByRole('button', { name: '对照两种方案' });
  await expect(run).toBeDisabled();
  expect(compares).toBe(0);
  await second.press('Enter');
  await page.getByText('ONNX 排序', { exact: true }).last().click();
  await run.click();
  await expect(page.getByText('计算超时，请稍后重试。')).toBeVisible();
  await expect(page.getByText(/物品 #7/)).toBeVisible();
  await expect(page.getByText(/本批结果不可比较/)).toBeVisible();
  expect(compares).toBe(1);
  await screens(page, 'diagnostic-model');
});

test('锁定规则排序比较向量重排，名次变化包含展示范围外的候选', async ({ page }) => {
  await page.route('**/api/debug/decisions?mode=*', (route) => {
    if (route.request().url().endsWith('mode=capabilities'))
      return route.fulfill({ json: { revision, options } });
    expect(route.request().postDataJSON().sides).toEqual([
      { rank: 'v1', rerank: 'mmr' },
      { rank: 'v1', rerank: 'dpp' },
    ]);
    const a = ['7', '9', '3', '4', '8', '6'];
    const b = ['7', '3', '4', '8', '6', '9'];
    return route.fulfill({
      json: {
        batchId,
        revision,
        mode: 'RANK',
        observedAt: 1735700000000,
        inputDigest: revision,
        preRankDigest: revision,
        comparable: true,
        reasons: ['SYNTHETIC'],
        sides: ['v1/mmr', 'v1/dpp'].map((requested, i) => ({
          requested,
          served: requested,
          status: 'OK',
          inputDigest: revision,
          stages: [{ name: 'RANK', elapsedMs: 0.3 }],
          items: (i ? b : a).slice(0, 3).map((itemId, k) => ({ itemId, position: k + 1 })),
        })),
        diff: a.map((itemId, i) => ({
          itemId,
          positionA: i + 1,
          positionB: b.indexOf(itemId) + 1,
          delta: i - b.indexOf(itemId),
        })),
      },
    });
  });
  await page.goto('/strategy-lab');
  await page.getByRole('combobox', { name: '选择样本' }).click();
  await page.getByText('catalog-a', { exact: true }).last().click();
  for (const [i, label] of ['规则排序 + MMR', '规则排序 + DPP'].entries()) {
    await page.getByRole('combobox', { name: '方案 ' + (i + 1) }).press('Enter');
    await page.getByText(label, { exact: true }).last().click();
  }
  await page.getByRole('button', { name: '对照两种方案' }).click();
  await expect(page.getByText(/#9 第 2 → 6 位/)).toBeVisible();
  await screens(page, 'diagnostic-vectors');
});
