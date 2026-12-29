import { randomUUID } from 'node:crypto';
import { test, expect, screens, items } from './fixture';
import type { Page } from '@playwright/test';

async function open(page: Page) {
  await page.goto('/me/search');
  const input = page.getByRole('combobox', { name: '搜索片名' });
  await expect(input).toBeVisible();
  await expect(page.getByText('调试用户')).toHaveCount(0);
  return input;
}

test('拼写输入结束才联想，键盘选词不直接交付，确认后保留反馈', async ({ page, events }) => {
  const prefixes: string[] = [];
  await page.route('**/api/me/suggestions', (route) => {
    const req = route.request();
    expect(req.method()).toBe('POST');
    expect(new URL(req.url()).search).toBe('');
    expect(req.headers().authorization).toMatch(/^Bearer test\./);
    const data = req.postDataJSON();
    expect(Object.keys(data).sort()).toEqual(['limit', 'locale', 'prefix']);
    prefixes.push(data.prefix);
    return route.fulfill({
      json: {
        dictionaryVersion: 'lab/7',
        suggestions: [
          { text: items[0].title, kind: 'title' },
          { text: '海上灯塔', kind: 'translation' },
        ],
      },
    });
  });
  const input = await open(page);
  await input.focus();
  // Firefox 的 fill 会在同一步完成整次输入法组合，这里显式保留尚未提交的拼音。
  await input.evaluate((el) => {
    el.dispatchEvent(new CompositionEvent('compositionstart', { bubbles: true }));
    Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!.call(el, 'hai');
    el.dispatchEvent(
      new InputEvent('input', {
        bubbles: true,
        data: 'hai',
        inputType: 'insertCompositionText',
        isComposing: true,
      }),
    );
  });
  await expect(input).toHaveValue('hai');
  await input.press('Enter');
  await page.waitForTimeout(340);
  expect(prefixes).toEqual([]);
  await input.evaluate((el) => {
    Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!.call(el, '海上');
    el.dispatchEvent(new CompositionEvent('compositionend', { bubbles: true, data: '海上' }));
    el.dispatchEvent(
      new InputEvent('input', { bubbles: true, data: '海上', inputType: 'insertCompositionText' }),
    );
  });
  const list = page.getByRole('listbox', { name: '搜索建议' });
  await expect(list).toBeVisible();
  await input.press('ArrowDown');
  await expect(list.getByRole('option').first()).toHaveAttribute('aria-selected', 'true');
  await screens(page, 'me-search-suggest');
  await input.press('Enter');
  await expect(input).toHaveValue(items[0].title);
  expect(events.some((x) => x.includes('/deliveries/'))).toBeFalsy();
  await page.getByRole('button', { name: '恢复原词' }).click();
  await expect(input).toHaveValue('海上');
  await input.press('Escape');
  await expect(list).toHaveCount(0);
  await input.press('Enter');
  await expect(page.getByRole('article')).toHaveCount(items.length);
  await expect(page.getByRole('heading', { name: '搜索结果' })).toBeVisible();
  expect(events.filter((x) => x.startsWith('PUT /api/me/deliveries/'))).toHaveLength(1);
  await screens(page, 'me-search-results');
  expect(new URL(page.url()).search).toBe('');
  const saved = await page.evaluate(() => JSON.stringify([sessionStorage, localStorage]));
  expect(saved).not.toContain('海上');
  await page.getByRole('link', { name: '管理偏好' }).click();
  await expect(page).toHaveURL(/\/me\/preferences$/);
  await page.goBack();
  await expect(page.getByText('上次搜索')).toBeVisible();
  await expect(input).toHaveValue('');
  await expect(page.getByRole('article')).toHaveCount(items.length);
  expect(events.filter((x) => x.startsWith('GET /api/me/deliveries/'))).toHaveLength(1);
  await input.fill('已修改');
  await expect(page.getByRole('article')).toHaveCount(0);
  await page.reload();
  await expect(input).toHaveValue('');
  expect(events.filter((x) => x.includes('/deliveries/'))).toHaveLength(2);
});

test('旧联想不覆盖新输入，联想失败时仍能搜索，纠错须确认', async ({ page }) => {
  let n = 0;
  const delivered: string[] = [];
  await page.route('**/api/me/suggestions', async (route) => {
    const prefix = route.request().postDataJSON().prefix;
    n++;
    if (prefix === '旧') await new Promise((resolve) => setTimeout(resolve, 720));
    if (prefix === '故障') return route.fulfill({ status: 503, json: {} });
    return route.fulfill({
      json: {
        dictionaryVersion: 'lab/4',
        suggestions: [{ text: prefix === '旧' ? '旧结果' : '春日来信', kind: 'correction' }],
      },
    });
  });
  await page.route('**/api/me/deliveries/*', async (route) => {
    const id = route.request().url().split('/').pop();
    delivered.push(route.request().postDataJSON().query);
    const now = Date.now();
    await route.fulfill({
      json: {
        operationId: id,
        deliveryId: randomUUID(),
        policyVersion: 'natural-text-v1',
        minRatioBps: 5000,
        minDurationMs: 1000,
        issuedAt: now,
        expiresAt: now + 300000,
        state: 'COMPLETE',
        measurable: false,
        emptyReason: 'NO_ELIGIBLE_ITEMS',
        degraded: false,
        items: [],
      },
    });
  });
  const input = await open(page);
  await input.fill('旧');
  await expect.poll(() => n).toBe(1);
  await input.fill('春日来兴');
  await expect(page.getByRole('option')).toContainText('春日来信');
  await page.waitForTimeout(790);
  await expect(page.getByText('旧结果')).toHaveCount(0);
  await page.getByRole('button', { name: '搜索', exact: true }).click();
  await expect(page.getByText('没有找到匹配内容')).toBeVisible();
  await expect(page.getByText('你是不是想找')).toBeVisible();
  await screens(page, 'me-search-empty');
  await page.getByRole('button', { name: '春日来信' }).click();
  await expect(input).toHaveValue('春日来信');
  expect(delivered).toEqual(['春日来兴']);
  await input.fill('故障');
  await expect(page.getByText(/暂时没有可用的联想/)).toBeVisible();
  await input.press('Enter');
  await expect.poll(() => delivered.length).toBe(2);
  expect(delivered[1]).toBe('故障');
});

test('合成样图预览、主动上传、图文检索和丢响应删除回查', async ({ page }) => {
  const ref = randomUUID();
  const calls: string[] = [];
  const input = await open(page);
  // WebKit 的路由拦截不返回 Blob 请求体，三个浏览器都在 XHR 发送点额外核对原始字节。
  await page.evaluate(() => {
    const send = XMLHttpRequest.prototype.send;
    XMLHttpRequest.prototype.send = function (body) {
      if (body instanceof Blob) Object.assign(window, { sentImage: body });
      return send.call(this, body);
    };
  });
  const samples = await page.evaluate(() =>
    ['蓝色海湾', '橙色落日', '绿色山丘', '紫色暮光'].map((label, n) => {
      const canvas = document.createElement('canvas');
      canvas.width = 144;
      canvas.height = 108;
      const g = canvas.getContext('2d')!;
      const gradient = g.createLinearGradient(0, 0, 0, 108);
      gradient.addColorStop(0, ['#2056ce', '#e95725', '#086347', '#6736b6'][n]);
      gradient.addColorStop(1, ['#398adf', '#ffb33f', '#2eb45c', '#bb49b8'][n]);
      g.fillStyle = gradient;
      g.fillRect(0, 0, 144, 108);
      g.fillStyle = '#fff5d9';
      g.beginPath();
      g.arc(85, 31, 15, 0, Math.PI * 2);
      g.fill();
      g.fillStyle = 'rgba(255,255,255,.2)';
      g.beginPath();
      g.ellipse(43, 112, 89, 46, 0, 0, Math.PI * 2);
      g.fill();
      g.fillStyle = 'rgba(0,5,32,.18)';
      g.beginPath();
      g.ellipse(125, 115, 83, 53, 0, 0, Math.PI * 2);
      g.fill();
      return { label, mediaType: 'image/png', data: canvas.toDataURL().split(',')[1] };
    }),
  );
  await page.route('**/api/me/image-examples', (route) => route.fulfill({ json: samples }));
  let command = '';
  await page.route('**/api/me/images/*', async (route) => {
    const req = route.request();
    const method = req.method();
    calls.push(method);
    expect(req.headers().authorization).toMatch(/^Bearer test\./);
    if (method === 'PUT') {
      command = req.url();
      expect(req.headers()['content-type']).toBe('image/png');
      const body = req.postDataBuffer();
      if (body) expect(body.toString('base64') === samples[0].data).toBe(true);
      return route.fulfill({
        json: { state: 'READY', imageRef: ref, expiresAt: Date.now() + 90000 },
      });
    }
    expect(req.url()).toBe(command);
    if (method === 'DELETE') return route.abort();
    return route.fulfill({
      json: { state: 'DELETED', imageRef: null, expiresAt: Date.now() + 90000 },
    });
  });
  const pick = page.getByRole('button', { name: '选择样图' });
  await pick.click();
  const dialog = page.getByRole('dialog');
  await dialog.getByRole('button', { name: '蓝色海湾' }).click();
  await screens(page, 'me-search-pictures');
  await dialog.getByRole('button', { name: /取\s*消/ }).click();
  await expect(dialog).toHaveCount(0);
  expect(calls).toEqual([]);
  await pick.click();
  await dialog.getByRole('button', { name: '蓝色海湾' }).click();
  await dialog.getByRole('button', { name: '确认上传' }).click();
  await expect(page.getByText(/图片已就绪/)).toBeVisible();
  expect(
    await page.evaluate(async (expected) => {
      const body = (window as Window & { sentImage?: Blob }).sentImage;
      return (
        body?.type === 'image/png' &&
        btoa(String.fromCharCode(...new Uint8Array(await body.arrayBuffer()))) === expected
      );
    }, samples[0].data),
  ).toBe(true);
  await input.fill('海上');
  const sent = page.waitForRequest('**/api/me/deliveries/*');
  await page.getByRole('button', { name: /^搜\s*索$/ }).click();
  expect((await sent).postDataJSON()).toEqual({
    scene: 'SEARCH',
    size: 10,
    query: '海上',
    imageRef: ref,
  });
  await expect(page.getByRole('article').first()).toBeVisible();
  await page.getByRole('button', { name: '移除图片' }).click();
  await expect(page.getByText(/服务端清理仍需核对/)).toBeVisible();
  await expect(page.locator('.me-image-tools img')).toHaveCount(0);
  await page.getByRole('button', { name: '核对清理' }).click();
  await expect(page.getByText('临时图片已移除。')).toBeVisible();
  expect(calls).toEqual(['PUT', 'DELETE', 'GET']);
  expect(await page.evaluate(() => JSON.stringify([sessionStorage, localStorage]))).not.toContain(
    ref,
  );
});
