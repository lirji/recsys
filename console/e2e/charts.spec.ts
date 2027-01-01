import { readFile } from 'node:fs/promises';
import type { Page, Locator } from '@playwright/test';
import { expect, screens, test } from '../e2e-extensions/fixture';

const evalTable = {
  fileName: 'metrics-one.csv',
  columns: 'variant k users precision recall ndcg map mrr hitrate coverage diversity novelty'.split(
    ' ',
  ),
  rows: [
    'base,10,31,0.1,0.15,0.13,0.2,0.1,0.5,0.48,0.64,0.74',
    'rank,10,30,0.11,0.15,0.14,0.23,0.19,0.6,0.52,0.54,0.78',
  ].map((x) => x.split(',')),
};
const files = [
  evalTable,
  {
    ...evalTable,
    fileName: 'metrics-two.csv',
    rows: [
      'base,10,31,0.1,0.15,0.16,0.2,0.1,0.5,0.48,0.64,0.74',
      'rank,10,30,0.11,0.15,0.12,0.23,0.19,0.6,0.52,0.54,0.78',
    ].map((x) => x.split(',')),
  },
  { fileName: 'other.csv', columns: ['name', 'value'], rows: [['独立原表', '21']] },
  {
    fileName: 'ab-report-1.csv',
    columns:
      'bucket impressions clicks ctr ctr_ci_low ctr_ci_high users lift_vs_base p_value significant'.split(
        ' ',
      ),
    rows: [
      'rank:A,10000,1000,0.1,0.09,0.11,500,,1,'.split(','),
      'rank:B,10000,1200,0.12,0.11,0.13,500,0.2,0.001,true'.split(','),
    ],
  },
  {
    fileName: 'ad-report-1.csv',
    columns: 'position impressions clicks conversions revenue ctr cvr ecpm avg_relevance'.split(
      ' ',
    ),
    rows: [
      '1,120,8,1,12,0.067,0.125,100,0.72'.split(','),
      'ALL,120,8,1,12,0.067,0.125,100,0.72'.split(','),
    ],
  },
];
async function reports(page: Page) {
  const reads: string[] = [],
    scripts: string[] = [];
  page.on('request', (r) => {
    if (r.resourceType() === 'script') scripts.push(new URL(r.url()).pathname);
  });
  await page.emulateMedia({ reducedMotion: 'reduce' });
  await page.route('**/api/console/report/index', (r) =>
    r.fulfill({
      json: files.map((f, i) => ({
        fileName: f.fileName,
        timestamp: 'run-' + i,
        modifiedAt: 10 - i,
        sizeBytes: 101,
      })),
    }),
  );
  await page.route('**/api/console/report/file?*', (r) => {
    const name = new URL(r.request().url()).searchParams.get('name')!;
    reads.push(name);
    return r.fulfill({ json: files.find((f) => f.fileName === name) });
  });
  return { reads, scripts };
}

async function selectComparison(page: Page) {
  await page.getByRole('button', { name: /趋势对比/ }).click();
  const picker = page.getByRole('combobox', { name: '趋势对比文件' });
  await picker.press('ArrowDown');
  for (const name of ['run-0', 'run-1'])
    await page.locator('.ant-select-item-option-content').getByText(name, { exact: true }).click();
  await picker.press('Escape');
}

function frame(page: Page, file: string) {
  return page.locator('[data-chart="' + file + '"]');
}
async function png(page: Page, chart: Locator, file: string) {
  const canvas = chart.locator('canvas').first();
  await expect(canvas).toBeVisible();
  const button = chart.getByRole('button', { name: '导出 PNG' });
  await expect(button).toBeEnabled();
  const [download] = await Promise.all([page.waitForEvent('download'), button.click()]);
  expect(download.suggestedFilename()).toBe(file);
  const bytes = await readFile(await download.path());
  expect(bytes.subarray(0, 8).toString('hex')).toBe('89504e470d0a1a0a');
  const size = await canvas.boundingBox();
  const data = await page.evaluate(
    async (url) => {
      const image = new Image();
      image.src = url;
      await image.decode();
      const canvas = document.createElement('canvas');
      const { width, height } = image;
      canvas.width = width;
      canvas.height = height;
      const ctx = canvas.getContext('2d')!;
      ctx.drawImage(image, 0, 0);
      const pixels = ctx.getImageData(0, 0, width, height).data;
      let color = 0,
        capLines = 0;
      // 误差须上、下端的连续深色横线需位于绘图区，不能只验证 canvas 的尺寸。
      for (let y = 64; y < height - 52; y++) {
        let run = 0;
        for (let x = 70; x < width - 32; x++) {
          const i = (y * width + x) * 4,
            r = pixels[i],
            g = pixels[i + 1],
            b = pixels[i + 2];
          if (Math.max(r, g, b) - Math.min(r, g, b) > 42) color++;
          if (Math.abs(r - 59) + Math.abs(g - 70) + Math.abs(b - 87) < 12) run++;
          else run = 0;
          if (run === 65) capLines++;
        }
      }
      return { color, capLines, width, height };
    },
    'data:image/png;base64,' + bytes.toString('base64'),
  );
  expect(Math.abs(data.width - size!.width * 2)).toBeLessThanOrEqual(2);
  expect(data.height).toBe(Math.round(size!.height * 2));
  expect(data.color).toBeGreaterThan(150);
  return data;
}
test('未知分类仅加载 CSV，其他可视化、图表内核和对比均未下载', async ({ page }) => {
  const { scripts } = await reports(page);
  await page.goto('/reports/other');
  await expect(page.getByText('独立原表')).toBeVisible();
  expect(scripts.filter((s) => /Viz-|ChartFrame-|ReportCompare-/.test(s))).toEqual([]);
  await expect(page.locator('canvas')).toHaveCount(0);
});
test('文件下载未完成时已请求本类脚本，索引没有该文件时不预取', async ({ page }) => {
  const { reads, scripts } = await reports(page);
  await page.goto('/reports/eval?file=metrics-missing.csv');
  await expect(page.getByText(/文件不在当前分类索引/)).toBeVisible();
  expect(reads).toEqual([]);
  expect(scripts.filter((s) => /Viz-|ChartFrame-|ReportCompare-/.test(s))).toEqual([]);

  let release!: () => void;
  const pending = new Promise<void>((resolve) => (release = resolve));
  await page.route('**/api/console/report/file?*', async (route) => {
    await pending;
    await route.fallback();
  });
  const file = page.waitForRequest('**/api/console/report/file?*');
  try {
    await page.goto('/reports/eval', { waitUntil: 'domcontentloaded' });
    await file;
    await expect.poll(() => scripts.filter((s) => s.includes('EvalViz-'))).toHaveLength(1);
    expect(reads).toEqual([]);
    expect(scripts.filter((s) => /AbViz-|AdReportViz-|ReportCompare-/.test(s))).toEqual([]);
  } finally {
    release();
  }
  await expect(frame(page, 'radar.png')).toBeVisible();
  expect(reads).toEqual([evalTable.fileName]);
  expect(scripts.filter((s) => s.includes('EvalViz-'))).toHaveLength(1);
});

test('只加载本类图，选两份才读对比，雷达和折线可导出', async ({ page }) => {
  const { reads, scripts } = await reports(page);
  await page.goto('/reports/eval');
  await png(page, frame(page, 'radar.png'), 'radar.png');
  expect(scripts.some((s) => s.includes('EvalViz-'))).toBe(true);
  expect(scripts.filter((s) => /AbViz-|AdReportViz-|ReportCompare-/.test(s))).toEqual([]);
  expect(reads).toEqual(['metrics-one.csv']);
  await selectComparison(page);
  await png(page, frame(page, 'trend-eval.png'), 'trend-eval.png');
  expect(scripts.filter((s) => s.includes('ReportCompare-'))).toHaveLength(1);
  expect(reads).toEqual(['metrics-one.csv', 'metrics-two.csv']);
  await screens(page, 'comparison');
});

test('图表刚可用时布局立即变窄，画布和导出随容器调整', async ({ page }) => {
  await reports(page);
  await page.addInitScript(() => {
    // 模拟组件首次挂载同一帧侧区展开。不要等第一次 resize 通知后再改变尺寸。
    const layout = new MutationObserver(() => {
      const host = document.querySelector<HTMLElement>('[data-chart="ab-report-ctr.png"]');
      if (!host?.querySelector('button:enabled') || !host.querySelector('canvas')) return;
      layout.disconnect();
      host.style.width = '310px';
    });
    layout.observe(document, { childList: true, subtree: true, attributes: true });
  });
  await page.goto('/reports/ab-report');
  const chart = frame(page, 'ab-report-ctr.png');
  await expect(chart).toHaveCSS('width', '310px');
  await expect(chart.locator('canvas').first()).toHaveCSS('width', '310px');
  const data = await png(page, chart, 'ab-report-ctr.png');
  expect(data.width).toBe(620);
  expect(data.capLines).toBeGreaterThanOrEqual(4);
});

test('置信须线与提示内容实际可见，导出为双倍分辨率非空 PNG', async ({ page }) => {
  await reports(page);
  await page.goto('/reports/ab-report');
  const chart = frame(page, 'ab-report-ctr.png');
  const result = await png(page, chart, 'ab-report-ctr.png');
  expect(result.capLines).toBeGreaterThanOrEqual(4);
  const canvas = chart.locator('canvas').first();
  const box = (await canvas.boundingBox())!;
  await canvas.hover({ position: { x: 52 + (box.width - 72) * 0.75, y: box.height / 2 } });
  await expect(chart).toContainText('rank:B');
  await expect(chart).toContainText('CI: [11, 13]');
  await expect(chart).toContainText('显著');
  await page.mouse.move(1, 1);
  await screens(page, 'confidence');
});
test('漏斗与仪表实际绘制，折叠后可再次导出', async ({ page }) => {
  await reports(page);
  await page.goto('/reports/ad-report');
  const toggle = page.getByRole('button', { name: /变现漏斗/ });
  await expect(frame(page, 'ad-funnel.png')).toBeVisible();
  await toggle.press('Enter');
  await expect(frame(page, 'ad-funnel.png')).not.toBeVisible();
  await toggle.press('Space');
  await png(page, frame(page, 'ad-funnel.png'), 'ad-funnel.png');
  for (const name of ['ad-ctr.png', 'ad-cvr.png', 'ad-ecpm.png'])
    await png(page, frame(page, name), name);
  await screens(page, 'gauges');
});

test('分类脚本失败仍展示并可导出原始 CSV，文件不重新请求', async ({ page }) => {
  const { reads } = await reports(page);
  await page.route('**/assets/EvalViz-*.js', (route) => route.abort('failed'));
  await page.goto('/reports/eval');
  await expect(page.getByText(/可视化未能加载/)).toBeVisible();
  await expect(page.getByRole('cell', { name: 'base', exact: true })).toBeVisible();
  const [download] = await Promise.all([
    page.waitForEvent('download'),
    page.getByText('导出 CSV').click(),
  ]);
  const csv = await readFile(await download.path(), 'utf8');
  expect(csv).toContain('base,10,31,0.1');
  expect(download.suggestedFilename()).toBe(evalTable.fileName);
  expect(reads).toEqual([evalTable.fileName]);
  await screens(page, 'chart-fallback');
});
test('对比模块故障局限在对比区域，主图仍可用', async ({ page }) => {
  const { reads } = await reports(page);
  await page.route('**/assets/ReportCompare-*.js', (route) => route.abort('failed'));
  await page.goto('/reports/eval');
  await expect(frame(page, 'radar.png')).toBeVisible();
  await selectComparison(page);
  await expect(page.getByText(/对比视图未能加载/)).toBeVisible();
  await expect(frame(page, 'radar.png').locator('canvas')).toBeVisible();
  expect(reads).toEqual([evalTable.fileName]);
});

test('竞价图无法下载时仍可检索和核对报价，原业务请求无重复', async ({ page }) => {
  let reads = 0;
  await page.route('**/api/search-ads?*', (route) => {
    reads++;
    return route.fulfill({
      json: {
        requestId: 'price',
        userId: 1,
        ads: [
          {
            adId: 1,
            advertiserId: 2,
            itemId: 4,
            title: '样例广告',
            position: 1,
            bidType: 'CPC',
            channel: 'KW_EXACT',
            ecpm: 6,
            chargedPrice: 0.7,
            pctrCalibrated: 0.05,
          },
        ],
      },
    });
  });
  await page.route('**/assets/AdBiddingChart-*.js', (route) => route.abort('failed'));
  await page.goto('/search-ads');
  await page.getByText('检索广告').click();
  await page.getByRole('button', { name: /竞价报价/ }).click();
  await expect(page.getByText(/报价图未能加载/)).toBeVisible();
  await expect(page.getByText('样例广告', { exact: true }).first()).toBeVisible();
  await expect(page.getByText('检索广告', { exact: true })).toBeEnabled();
  expect(reads).toBe(1);
});
