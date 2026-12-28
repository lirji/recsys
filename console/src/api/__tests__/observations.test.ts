import { afterEach, expect, it } from 'vitest';
import {
  beginObservation,
  endObservation,
  observeAsAdmin,
  observations,
  clearObservations,
  pauseObservations,
  grafanaLink,
  traceCandidate,
} from '../observations';
import { revokeExposureSession } from '../../exposure/identity';

afterEach(() => observeAsAdmin(false));
const begin = () => beginObservation('get', '/api/recommend');
it('仅当前管理员可记录白名单摘要，暂停、清空和撤销让在途记录过期', () => {
  expect(begin()).toBeUndefined();
  observeAsAdmin(true);
  expect(beginObservation('post', '/api/ad/click')).toBeUndefined();
  expect(beginObservation('get', '/api/user/42/interests')).toBeUndefined();
  const stale = begin();
  pauseObservations(true);
  pauseObservations(false);
  endObservation(stale, 200, {});
  const previous = begin();
  clearObservations();
  endObservation(previous, 200, {});
  expect(observations().rows).toHaveLength(0);
  for (let i = 0; i < 101; i++)
    endObservation(
      begin(),
      503,
      { traceId: 'abcd1234', requestId: 'bad?secret', message: 'secret' },
      'SERVICE_UNAVAILABLE',
    );
  expect(observations().rows).toHaveLength(100);
  expect(JSON.stringify(observations())).not.toContain('secret');
  const pending = begin();
  revokeExposureSession();
  endObservation(pending, 200, {});
  expect(observations().rows).toHaveLength(0);
});
it('仅合法完整候选可用于受配的追踪外链', () => {
  const id = 'a'.repeat(32);
  for (const v of ['0'.repeat(32), '12345678', 'a/b', '']) expect(traceCandidate(v)).toBe(false);
  for (const url of [
    'http://example.org',
    'https://user@example.org',
    'https://example.org?q=1',
    'javascript:test',
  ])
    expect(grafanaLink('trace', id, url)).toBeUndefined();
  expect(grafanaLink('trace', '12345678', 'https://grafana.test')).toBeUndefined();
  const url = new URL(grafanaLink('trace', id, 'https://grafana.test/base/')!);
  expect(url.pathname).toBe('/base/explore');
  expect(JSON.parse(url.searchParams.get('panes')!).rec.queries[0].query).toBe(id);
});
