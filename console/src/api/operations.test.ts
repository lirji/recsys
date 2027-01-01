import { describe, expect, it } from 'vitest';
import { validatePreview } from './operations';

describe('冻结样本对比', () => {
  const side = { ids: ['9007199254740993'], metrics: { coverage: 1 }, parsed: '' };
  const p = { batch: 'b', version: '2', proof: 'a'.repeat(64), before: side, after: side };
  it('保留长整型的原始字符串', () => {
    expect(validatePreview(p, 'b', '2')).toBe(p);
  });
  it.each([
    { batch: 'c' },
    { version: '3' },
    { proof: '' },
    { after: { ...side, ids: ['1', '1'] } },
    { before: { ...side, metrics: { coverage: Infinity } } },
  ])('拒绝不一致或损坏的回执 %j', (changes) => {
    expect(() => validatePreview({ ...p, ...changes }, 'b', '2')).toThrow();
  });
});
