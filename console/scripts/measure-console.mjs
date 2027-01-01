// 从浏览器实际请求的文件统计首次加载量，避免把 dist 下所有可选模块算进首屏。
// 单独浏览器上下文、无网关、无真实凭据。时间作为实验记录，字节和可用性作为门禁。
import { chromium } from '@playwright/test';
import { readFileSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { gzipSync } from 'node:zlib';
import assert from 'node:assert/strict';

const origin = 'http://127.0.0.1:4175';
const root = resolve(process.env.CONSOLE_DIST ?? 'dist');
const rounds = Number(process.env.CONSOLE_RUNS ?? 3);
assert(Number.isSafeInteger(rounds) && rounds > 0 && rounds <= 50);
const delay = Number(process.env.CONSOLE_DELAY_MS ?? 0);
assert(Number.isSafeInteger(delay) && delay >= 0 && delay <= 1000);
const reports = {
  'ab-report': [
    'bucket impressions clicks ctr ctr_ci_low ctr_ci_high users lift_vs_base p_value significant',
    'rank:A,10000,1000,0.1,0.09,0.11,500,,1,',
    'rank:B,10000,1200,0.12,0.11,0.13,500,0.2,0.001,true',
  ],
  metrics: [
    'variant k users precision recall ndcg map mrr hitrate coverage diversity novelty',
    'base,10,31,0.1,0.15,0.13,0.2,0.1,0.5,0.48,0.64,0.74',
    'rank,10,30,0.11,0.15,0.14,0.23,0.19,0.6,0.52,0.54,0.78',
  ],
  'ad-report': [
    'position impressions clicks conversions revenue ctr cvr ecpm avg_relevance',
    '1,120,8,1,12,0.067,0.125,100,0.72',
    'ALL,120,8,1,12,0.067,0.125,100,0.72',
  ],
  other: ['job value', 'example,21'],
};
const index = Object.keys(reports).map((key) => ({
  fileName: key + '-20261017.csv',
  timestamp: '20261017',
  category: key === 'metrics' ? 'eval' : key,
  modifiedAt: 1,
  sizeBytes: 100,
}));
const files = index.map((entry, i) => {
  const [cols, ...rows] = Object.values(reports)[i];
  return { ...entry, columns: cols.split(' '), rows: rows.map((r) => r.split(',')) };
});
const sponsor = {
  adId: 7,
  advertiserId: 1,
  itemId: 1,
  title: '浏览器样本',
  position: 1,
  bidType: 'CPC',
  channel: 'KW_EXACT',
  ecpm: 6,
  chargedPrice: 0.7,
  pctrCalibrated: 0.05,
};
function response(url, size) {
  switch (url.pathname) {
    case '/api/recommend':
      return { userId: 1, scene: 'feed', items: [{ itemId: 1, score: 1, recallFrom: ['HOT'] }] };
    case '/api/console/items':
      return [{ itemId: 1, title: '推荐样本' }];
    case '/api/search-ads':
      return { userId: 1, requestId: 'lab', ads: [sponsor] };
    case '/api/advertiser/permissions':
      return { createAdvertiser: true, editAds: true, manageAdvertiser: true, reviewAds: true };
    case '/api/advertiser':
      return Array.from({ length: size }, (_, i) => ({
        advertiserId: i + 1,
        name: '样本-' + String(i + 1).padStart(3, '0'),
        dailyBudget: 100,
        status: 'active',
        remainingBudget: 60,
        spentToday: 40,
      }));
    case '/api/experiment':
      return {
        staticEnabled: true,
        enabled: true,
        staticLayers: { rank: { enabled: true, variants: { A: 50, B: 50 } } },
        overrides: {},
      };
    case '/api/console/report/index':
      return index;
    case '/api/console/report/file':
      return files.find((f) => f.fileName === url.searchParams.get('name'));
  }
}
const sizes = new Map();
function gzip(path) {
  if (!sizes.has(path)) sizes.set(path, gzipSync(readFileSync(join(root, path))).length);
  return sizes.get(path);
}
const cases = [
  { path: '/login', text: '内部调试台 · 使用演示账号登录' },
  { path: '/bucket-board', chart: true },
  { path: '/recommend', text: '推荐样本' },
  { path: '/search-ads', text: '浏览器样本' },
  { path: '/reports/other', text: 'example' },
  ...['eval', 'ad-report', 'ab-report'].map((name) => ({ path: '/reports/' + name, chart: true })),
  ...[10, 200, 5000].map((count) => ({ path: '/advertiser', count, text: '样本-001' })),
];
const results = [];
const nextPaint = (page) =>
  page.evaluate(
    () =>
      new Promise((done) =>
        requestAnimationFrame(() => requestAnimationFrame(() => done(performance.now()))),
      ),
  );
async function visiblePixels(page) {
  // 按帧取很小的副本，等画布已有可见内容，避免将空白 canvas 初次挂载当成图表就绪。
  const ready = await page.waitForFunction(
    () => {
      const canvas = document.querySelector('main canvas');
      if (!canvas || !canvas.width || !canvas.clientWidth) return false;
      const preview = document.createElement('canvas');
      preview.width = 64;
      preview.height = 32;
      const ctx = preview.getContext('2d');
      ctx.drawImage(canvas, 0, 0, 64, 32);
      const pixels = ctx.getImageData(0, 0, 64, 32).data;
      let count = 0;
      for (let i = 0; i < pixels.length; i += 4)
        if (pixels[i + 3] > 20 && Math.min(pixels[i], pixels[i + 1], pixels[i + 2]) < 236) count++;
      return count >= 8 ? performance.now() : false;
    },
    null,
    { timeout: 12000 },
  );
  const time = await ready.jsonValue();
  await ready.dispose();
  return time;
}
async function measure(browser, { path, text, chart, count }, round) {
  const page = await browser.newPage({
    viewport: { width: 1440, height: 900 },
    deviceScaleFactor: 1,
    reducedMotion: 'no-preference',
    serviceWorkers: 'block',
  });
  page.setDefaultTimeout(12000);
  const unexpected = [];
  const scripts = new Set();
  const reads = [];
  const name = count ? path + '-' + count : path;
  const record = async (label, readyMs, extra = {}) => {
    const tasks = await page.evaluate(() => window.longTasks.slice());
    results.push({
      label,
      round,
      gzipBytes: [...scripts].reduce((sum, file) => sum + gzip(file), 0),
      files: scripts.size,
      readyMs,
      longTasks: tasks.length,
      longMs: tasks.reduce((sum, t) => sum + t, 0),
      ...extra,
    });
  };
  try {
    page.on('pageerror', (e) => unexpected.push(e.message));
    await page.addInitScript(() => {
      if (location.pathname !== '/login') {
        const claims = btoa(JSON.stringify({ iss: 'lab', sub: 'operator', roles: ['ADMIN'] }));
        localStorage.setItem('recsys_roles', '["ADMIN"]');
        localStorage.setItem('recsys_token', 'fixture.' + claims + '.example');
        localStorage.setItem('recsys_username', 'operator');
      } else {
        // 在浏览器内按帧观察。自动化轮询可能在入场动画期间就报告文本可见。
        let previous;
        const observeLogin = () => {
          const card = document.querySelector('.lpa-card');
          const controls = [
            card?.querySelector('input[autocomplete="username"]'),
            card?.querySelector('input[type="password"]'),
            card?.querySelector('button[type="submit"]'),
          ];
          const rect = card?.getBoundingClientRect();
          if (
            rect &&
            Number(getComputedStyle(card).opacity) >= 0.999 &&
            controls.every(
              (element) =>
                element &&
                !element.disabled &&
                element.getClientRects().length &&
                getComputedStyle(element).visibility === 'visible',
            )
          ) {
            if (
              previous &&
              Math.abs(previous.left - rect.left) < 0.5 &&
              Math.abs(previous.top - rect.top) < 0.5
            ) {
              window.formMs = performance.now();
              return;
            }
            previous = rect;
          } else {
            previous = undefined;
          }
          requestAnimationFrame(observeLogin);
        };
        requestAnimationFrame(observeLogin);
      }
      window.longTasks = [];
      new PerformanceObserver((list) =>
        window.longTasks.push(...list.getEntries().map((e) => e.duration)),
      ).observe({ type: 'longtask' });
      document.addEventListener('input', () => (window.inputAt = performance.now()), true);
    });
    await page.route('**/*', async (route) => {
      // 每个资源和接口独立增加同样的等待，暴露串行下载。没有模拟带宽或丢包。
      if (delay) await new Promise((done) => setTimeout(done, delay));
      const req = route.request();
      const url = new URL(req.url());
      if (url.origin === origin && req.method() === 'GET') {
        if (req.resourceType() === 'document' && url.pathname === path)
          return route.fulfill({ path: join(root, 'index.html') });
        if (/^\/assets\/[\w.-]+$/.test(url.pathname)) {
          if (req.resourceType() === 'script') scripts.add(url.pathname);
          return route.fulfill({ path: join(root, url.pathname) });
        }
        const data = response(url, count);
        if (data !== undefined) {
          reads.push(url.pathname);
          return route.fulfill({ json: data });
        }
      }
      unexpected.push(req.method() + ' ' + url.pathname);
      return route.abort();
    });
    await page.goto(origin + path, { waitUntil: 'domcontentloaded' });
    if (path === '/search-ads') await page.getByText('检索广告').click();
    let readyMs;
    if (chart) {
      readyMs = await visiblePixels(page);
      await nextPaint(page);
    } else {
      await page
        .locator(path === '/login' ? 'body' : 'main')
        .getByText(text, { exact: false })
        .first()
        .waitFor({ state: 'visible' });
      readyMs = await nextPaint(page);
    }
    if (count) {
      const target = '样本-' + String(count).padStart(3, '0');
      const input = page.getByLabel('查找记录', { exact: true });
      await input.fill(target);
      await page.waitForFunction((target) => {
        const rows = document.querySelectorAll('main tr[data-row-key]');
        return rows.length === 1 && rows[0].textContent.includes(target);
      }, target);
      const filterMs = (await nextPaint(page)) - (await page.evaluate(() => window.inputAt));
      assert.equal(reads.filter((path) => path === '/api/advertiser').length, 1);
      await record(name, readyMs, { filterMs });
    } else if (path === '/login') {
      const frame = await page.waitForFunction(() => window.formMs || false);
      await record(name, readyMs, { formMs: await frame.jsonValue() });
      await frame.dispose();
    } else {
      await record(name, readyMs);
    }
    if (path === '/reports/ab-report') {
      const link = page.getByRole('link', { name: '在桶对比大盘查看' });
      const before = scripts.size;
      await link.evaluate((el) =>
        el.addEventListener('click', () => (window.linkAt = performance.now()), { once: true }),
      );
      await link.click();
      await page.getByRole('link', { name: /原报表/ }).waitFor({ state: 'visible' });
      const ready = await visiblePixels(page);
      await nextPaint(page);
      await record(name + '-to-board', ready, {
        switchMs: ready - (await page.evaluate(() => window.linkAt)),
        extraFiles: scripts.size - before,
      });
    }
    if (path === '/search-ads') {
      assert.equal(await page.locator('main canvas').count(), 0);
      assert(![...scripts].some((s) => s.includes('AdBiddingChart')));
      const button = page.getByRole('button', { name: /竞价报价/ });
      await button.evaluate((el) =>
        el.addEventListener('click', () => (window.chartAt = performance.now()), { once: true }),
      );
      await button.click();
      const ready = await visiblePixels(page);
      await nextPaint(page);
      await record(name + '-open', ready, {
        expandMs: ready - (await page.evaluate(() => window.chartAt)),
      });
      const loaded = [...scripts];
      await button.click();
      await page.locator('main canvas').first().waitFor({ state: 'hidden' });
      await button.evaluate((el) =>
        el.addEventListener('click', () => (window.chartAt = performance.now()), { once: true }),
      );
      await button.click();
      const reopened = await visiblePixels(page);
      await nextPaint(page);
      await record(name + '-reopen', reopened, {
        expandMs: reopened - (await page.evaluate(() => window.chartAt)),
      });
      assert.deepEqual([...scripts], loaded, '二次展开不应再次加载脚本');
      assert.equal(reads.filter((path) => path === '/api/search-ads').length, 1);
    }
    assert.deepEqual(unexpected, [], path + ' 发现非预期请求或未捕获错误');
    assert.ok(scripts.size >= 2);
  } catch (error) {
    console.error(
      name,
      unexpected,
      await page
        .locator('body')
        .innerText()
        .catch(() => ''),
    );
    throw error;
  } finally {
    await page.close();
  }
}
const browser = await chromium.launch();
console.log('Chromium', browser.version(), '1440x900 · 独立上下文 · 每组', rounds, '次');
try {
  for (let i = 0; i < rounds; i++) {
    for (const task of cases) await measure(browser, task, i + 1);
  }
} finally {
  await browser.close();
}
function median(values) {
  const sorted = [...values].sort((a, b) => a - b);
  return (sorted[Math.floor(sorted.length / 2)] + sorted[Math.ceil(sorted.length / 2) - 1]) / 2;
}
const summary = [...new Set(results.map((r) => r.label))].map((label) => {
  const group = results.filter((r) => r.label === label);
  const item = { label, gzipBytes: Math.max(...group.map((r) => r.gzipBytes)) };
  for (const key of [
    'files',
    'readyMs',
    'formMs',
    'filterMs',
    'expandMs',
    'switchMs',
    'extraFiles',
    'longTasks',
    'longMs',
  ]) {
    if (group[0][key] !== undefined)
      item[key] = Math.round(median(group.map((r) => r[key])) * 10) / 10;
  }
  if (group.length >= 20) {
    for (const key of ['readyMs', 'formMs', 'filterMs', 'expandMs', 'switchMs']) {
      if (group[0][key] !== undefined) {
        const sorted = group.map((r) => r[key]).sort((a, b) => a - b);
        item[key + 'P95'] = Math.round(sorted[Math.ceil(sorted.length * 0.95) - 1] * 10) / 10;
      }
    }
  }
  return item;
});
// Chromium 生产包在 12cd4f01 与第二轮的实测对照见 RESULT.md。
// 同一次浏览器访问中按路径去重，各文件单独 gzip。重复试验取最大值，避免中位数掩盖超限。
const budgets = {
  '/login': 380000,
  '/bucket-board': 680000,
  '/recommend': 475000,
  '/search-ads': 490000,
  '/search-ads-open': 695000,
  '/search-ads-reopen': 695000,
  '/reports/other': 455000,
  '/reports/eval': 665000,
  '/reports/ad-report': 665000,
  '/reports/ab-report': 680000,
  '/reports/ab-report-to-board': 690000,
  '/advertiser-10': 470000,
  '/advertiser-200': 470000,
  '/advertiser-5000': 470000,
};
console.table(summary);
console.log(JSON.stringify({ summary, results, delay }));
assert.deepEqual(summary.map((row) => row.label).sort(), Object.keys(budgets).sort());
if (!process.argv.includes('--measure-only')) {
  const over = summary.filter((row) => row.gzipBytes > budgets[row.label]);
  assert.equal(
    over.length,
    0,
    over
      .map(
        ({ label, gzipBytes }) => label + ' JS gzip ' + gzipBytes + ' > ' + budgets[label] + ' B',
      )
      .join('\n'),
  );
  console.log('通过 ' + summary.length + ' 项脚本预算与交互检查');
}
