import { describe, expect, it, vi } from 'vitest';
import { parseSuggestions, parseSamples, parseImage } from '../personalSearch';
import { consoleFeatures } from '../../config/features';

vi.mock('../client', () => ({ http: { request: vi.fn() } }));
describe('受权检索', () => {
  it('子能力不能单独开启', () => {
    expect(
      consoleFeatures('personal-images,personal-suggestions,personal-search').personalImages,
    ).toBe(false);
    expect(consoleFeatures('personal,personal-images').personalImages).toBe(false);
    expect(consoleFeatures('personal,personal-search,personal-images').personalImages).toBe(true);
  });
  it('拒绝错误版本、重复建议和未知来源', () => {
    const row = { kind: 'title', text: '海上' };
    const data = { dictionaryVersion: 'g/7', suggestions: [row] };
    expect(parseSuggestions(data, 6)).toEqual([row]);
    expect(() => parseSuggestions({ ...data, suggestions: [row, row] }, 6)).toThrow();
    expect(() => parseSuggestions({ ...data, dictionaryVersion: 'test' }, 6)).toThrow();
    expect(() =>
      parseSuggestions({ ...data, suggestions: [{ ...row, kind: 'history' }] }, 6),
    ).toThrow();
  });
  it('拒绝外链、无效图像和带引用的删除状态', () => {
    const ref = 'bbbbbbbb-1111-1111-1111-111111111111';
    const image = { label: '蓝色', mediaType: 'image/png', data: 'https://example.invalid' };
    expect(() => parseSamples([image, image])).toThrow();
    expect(() => parseImage({ state: 'DELETED', expiresAt: 10, imageRef: ref })).toThrow();
    expect(() => parseImage({ state: 'READY', expiresAt: 10, imageRef: null })).toThrow();
    expect(parseImage({ state: 'READY', expiresAt: 10, imageRef: ref }).imageRef).toBe(ref);
  });
});
