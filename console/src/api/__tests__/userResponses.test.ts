import { expect, it, vi } from 'vitest';
import { http } from '../client';
import { getInterests, saveInterests } from '../user';
import { getUserProfile } from '../user360';
import { reportBehavior, makeEvent } from '../behavior';

vi.mock('../client', () => ({ http: { get: vi.fn(), post: vi.fn() } }));

it.each([{ userId: 2, categories: [] }, { userId: 1, categories: [13] }, { userId: 1 }, null])(
  '兴趣读取拒绝错对象和异常形状 %j',
  async (data) => {
    vi.mocked(http.get).mockResolvedValueOnce({ data });
    await expect(getInterests(1)).rejects.toMatchObject({ code: 'USER_INTEREST_QUERY_FAILED' });
  },
);
it.each([
  { userId: 1, categories: ['Drama'] },
  { userId: 1, categories: ['Comedy'], ok: true },
  { userId: 2, categories: ['Drama'], ok: true },
  null,
])('兴趣回执必须匹配本次提交 %j', async (data) => {
  vi.mocked(http.post).mockResolvedValueOnce({ data });
  await expect(saveInterests(1, ['Drama'])).rejects.toMatchObject({
    code: 'USER_INTEREST_WRITE_RESULT_UNKNOWN',
  });
});
it('画像拒绝错目标，行为写入只接受明确确认', async () => {
  vi.mocked(http.get).mockResolvedValueOnce({ data: { userId: 2 } });
  await expect(getUserProfile(1)).rejects.toMatchObject({ code: 'CONSOLE_USER_DATA_UNAVAILABLE' });
  for (const ok of [true, false, undefined, 1, 'true']) {
    vi.mocked(http.post).mockResolvedValueOnce({ data: { ok } });
    await expect(reportBehavior(makeEvent(1, 4, 'CLICK', 'search'))).resolves.toBe(ok === true);
  }
});
