import { expect, test as base } from '@playwright/test';
import { screens } from '../e2e-extensions/fixture';
import { randomUUID } from 'node:crypto';

const titles = [
  '海上钢琴师',
  '窗边的小豆豆',
  '漫长旅程 · A Very Long Title With A Journey Through The Mountains And The Sea (2026)',
  '小城之春',
];
const categories = ['剧情', '动画', '纪录', '剧情'];
export const items = titles.map((title, i) => ({
  title,
  category: categories[i],
  description: '一起走进故事，听听主角的选择。',
  position: i + 1,
  itemId: String(10 + i),
  exposureId: randomUUID(),
  receiptRef: randomUUID(),
  reasonRef: i === 0 ? randomUUID() : null,
}));
export const did = randomUUID();
export const sessionRef = randomUUID();

export const test = base.extend<{ events: string[] }>({
  events: async ({ baseURL }, run) => {
    expect(baseURL).toBeTruthy();
    await run([]);
  },
  page: async ({ page, baseURL, events }, run) => {
    const unexpected: string[] = [],
      errors: Error[] = [];
    page.on('pageerror', (e) => errors.push(e));
    await page.addInitScript(() => {
      const issuer = 'http://127.0.0.1:4197',
        client = 'personal-fixture-org-test';
      const payload = btoa(
        JSON.stringify({
          iss: issuer,
          aud: client,
          azp: client,
          name: 'pilot',
          sub: 'guest',
          owner: 'test',
          sid: 'device-1',
          exp: Math.floor(Date.now() / 1000) + 3600,
        }),
      );
      sessionStorage.setItem(
        'oidc.user:' + issuer + ':' + client,
        JSON.stringify({
          access_token: 'test.' + payload + '.test',
          token_type: 'Bearer',
          profile: { sub: 'guest' },
          expires_at: Math.floor(Date.now() / 1000) + 3600,
        }),
      );
    });
    await page.route('**/*', async (route) => {
      const req = route.request(),
        url = new URL(req.url());
      if (url.origin === baseURL && !url.pathname.startsWith('/api/')) return route.continue();
      unexpected.push(req.method() + ' ' + url.pathname);
      return route.abort();
    });
    let revision = 0,
      visible = items.slice(),
      ruleId = randomUUID();
    const results = new Map<string, unknown>();
    const receipts = new Set<string>();
    await page.route('**/api/me/**', async (route) => {
      const req = route.request(),
        url = new URL(req.url());
      const path = url.pathname,
        id = path.split('/').pop()!,
        data = req.postDataJSON() ?? {};
      events.push(req.method() + ' ' + path + ' ' + (data.kind ?? data.action ?? ''));
      if (req.method() === 'PUT') {
        expect(req.headers().authorization).toMatch(/^Bearer test\./);
        expect(data).not.toHaveProperty('userId');
        expect(data).not.toHaveProperty('actor');
      }
      if (path === '/api/me/preferences')
        return route.fulfill({
          json: {
            revision: String(revision),
            writable: true,
            sessions: true,
            items:
              revision === 1
                ? [
                    {
                      kind: 'BLOCK_ITEM',
                      ruleId,
                      targetType: 'ITEM',
                      target: '10',
                      version: '1',
                      expiresAt: null,
                    },
                  ]
                : [],
            nextCursor: null,
          },
        });
      if (path.includes('/reasons/'))
        return route.fulfill({
          json: { templateCode: 'TRENDING', safeLabel: '近期热门', actionAllowed: true },
        });
      if (req.method() === 'GET' && results.has(path)) {
        const prior = results.get(path) as Record<string, unknown>;
        return route.fulfill({
          json: path.includes('/deliveries/') ? { ...prior, items: visible } : prior,
        });
      }
      if (req.method() !== 'PUT') return route.fulfill({ status: 404, json: {} });
      let json: unknown;
      if (path.includes('/deliveries/')) {
        const now = Date.now();
        json = {
          operationId: id,
          deliveryId: did,
          state: 'COMPLETE',
          policyVersion: 'natural-text-v1',
          minRatioBps: 5000,
          minDurationMs: 1000,
          issuedAt: now,
          expiresAt: now + 300000,
          measurable: true,
          degraded: false,
          emptyReason: null,
          items: visible,
        };
      } else if (path.includes('/receipts/')) {
        if (data.kind === 'VISIBLE') {
          expect(data.minRatioBps).toBe(5000);
          expect(data.durationMs).toBeGreaterThanOrEqual(1000);
          expect(data.visible && data.focused).toBe(true);
          receipts.add(data.exposureId);
        }
        const ready = receipts.has(data.exposureId);
        json = {
          commandId: id,
          receiptId: randomUUID(),
          exposureId: data.exposureId,
          policyVersion: data.policyVersion,
          kind: data.kind,
          state: ready ? 'COMPLETED' : 'PENDING',
          qualified: ready,
          reasonCode: null,
        };
      } else if (path.includes('/preference-commands/')) {
        expect(data.expectedVersion).toBe(String(revision));
        if (data.kind === 'BLOCK_ITEM') {
          visible = visible.filter((x) => x.itemId !== data.itemId);
          ruleId = randomUUID();
        }
        if (data.kind === 'REVOKE') {
          expect(data.ruleId).toBe(ruleId);
          visible = items.slice();
        }
        revision++;
        json = {
          commandId: id,
          state: 'COMPLETED',
          kind: data.kind,
          ruleId,
          revision: String(revision),
        };
      } else if (path.includes('/sessions/') || path.includes('/session-events/')) {
        json = {
          commandId: id,
          sessionRef,
          action: data.action ?? 'EVENT',
          state: data.action === 'CLOSE' ? 'CLOSED' : 'OPEN',
          policyVersion: 'session-v1',
          expiresAt: Date.now() + 300000,
          generation: data.seq ? '2' : '1',
          seq: data.seq ?? null,
        };
      } else {
        unexpected.push(path);
        return route.abort();
      }
      results.set(path, json);
      return route.fulfill({ json });
    });
    await run(page);
    expect(errors).toEqual([]);
    expect(unexpected).toEqual([]);
  },
});
export { expect, screens };
