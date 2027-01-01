import { test, expect } from '@playwright/test';
import { readFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { once } from 'node:events';
import { join } from 'node:path';
import { installTestIdentity } from './fixture';
import { traceId } from './evidence';

// WebKit 启用 page.route 后会把缓存头改为 no-cache。使用独占的回环端口，
// 让最终接收端直接核对首查、重试和再次打开。只提供本次静态产物和合成数据。
test('调用树每次到达 HTTP 服务时都禁止缓存', async ({ page }) => {
  const headers: (string | undefined)[] = [];
  const unexpected: string[] = [];
  const errors: Error[] = [];
  page.on('pageerror', (error) => errors.push(error));
  await installTestIdentity(page, 'ADMIN');
  const server = createServer((request, response) => {
    const path = new URL(request.url ?? '/', 'http://127.0.0.1').pathname;
    const data = (body: unknown, status = 200) => {
      response.writeHead(status, {
        'Content-Type': 'application/json',
        'Cache-Control': 'no-store',
      });
      response.end(JSON.stringify(body));
    };
    if (request.method === 'GET') {
      if (path === '/recommend' || /^\/assets\/[\w-]+\.(js|css)$/.test(path)) {
        const file = path === '/recommend' ? 'index.html' : path;
        const type = path.endsWith('.js')
          ? 'text/javascript'
          : path.endsWith('.css')
            ? 'text/css'
            : 'text/html';
        try {
          const bytes = readFileSync(join('.vite/extensions', file));
          response.writeHead(200, {
            'Content-Type': type,
            'Content-Security-Policy':
              "default-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; connect-src 'self'; base-uri 'none'",
          });
          return response.end(bytes);
        } catch {
          unexpected.push(path);
          return data({}, 404);
        }
      }
      if (path === '/favicon.ico') return data({}, 404);
      if (path === '/api/advertiser/permissions')
        return data({
          reviewAds: false,
          editAds: false,
          createAdvertiser: false,
          manageAdvertiser: false,
        });
      if (path === '/api/recommend') return data({ userId: 1, scene: 'feed', traceId, items: [] });
      if (path === '/api/console/system/health') return data([]);
      if (path === '/api/console/system/metrics')
        return data({ available: false, checkedAt: 1700000000000 });
      if (path === '/api/console/traces/' + traceId) {
        headers.push(request.headers['cache-control']);
        return data({ code: 'NOT_FOUND' }, 404);
      }
    }
    unexpected.push(request.method + ' ' + path);
    return data({}, 403);
  });
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  try {
    const address = server.address();
    if (!address || typeof address === 'string') throw new Error('未取得隔离 HTTP 服务地址');
    await page.goto('http://127.0.0.1:' + address.port + '/recommend');
    await page
      .getByText(/调试信息/)
      .first()
      .click();
    await page.getByRole('link', { name: '查看请求记录' }).click();
    const drawer = page.getByRole('dialog');
    await drawer.getByRole('button', { name: '查询调用树' }).click();
    await expect(drawer).toContainText('未查到调用树');
    await drawer.getByRole('button', { name: '重试读取' }).click();
    await expect.poll(() => headers.length).toBe(2);
    await expect(drawer).toContainText('未查到调用树');
    await drawer.getByRole('button', { name: '收起调用树' }).click();
    await drawer.getByRole('button', { name: '查询调用树' }).click();
    await expect.poll(() => headers.length).toBe(3);
    await expect(drawer).toContainText('未查到调用树');
    expect(headers).toEqual(['no-store', 'no-store', 'no-store']);
    expect(unexpected).toEqual([]);
    expect(errors).toEqual([]);
  } finally {
    server.close();
    server.closeAllConnections();
  }
});
