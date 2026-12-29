import { expect, test } from 'vitest';
import { consoleFeatures } from '../../../config/features';
import { inspectTrace } from '../inspectTrace';

const root = {
  spanId: '1',
  parentId: null,
  service: 'gateway',
  operation: 'GET /',
  startOffsetUs: 0,
  durationUs: 100,
  status: 'OK' as const,
  depth: 0,
};
const child = {
  ...root,
  spanId: '2',
  parentId: '1',
  startOffsetUs: 10,
  durationUs: 50,
  depth: 1,
  status: 'ERROR' as const,
};
const report = { rootStartMs: 100, durationUs: 100, warnings: [], spans: [root, child] };

test('只在同时启用调用树与诊断时出现', () => {
  expect(consoleFeatures('trace-assistant').traceAssistant).toBe(false);
  expect(consoleFeatures('traces').traceAssistant).toBe(false);
  expect(consoleFeatures('traces,trace-assistant').traceAssistant).toBe(true);
});

test('证据冲突、未来时间、截断或缺根时不归因', () => {
  expect(inspectTrace({ ...report, spans: [] })).toBeNull();
  expect(inspectTrace({ ...report, warnings: ['服务端已截断'] })).toBeNull();
  expect(inspectTrace({ ...report, rootStartMs: Date.now() + 10000 })).toBeNull();
  expect(inspectTrace({ ...report, spans: [root, { ...child, durationUs: 200 }] })).toBeNull();
  expect(inspectTrace({ ...report, spans: [root, { ...child, durationUs: null }] })).toBeNull();
});

test('兄弟区间合并后计算覆盖，忽略不可信操作文本', () => {
  const result = inspectTrace({
    ...report,
    spans: [
      root,
      child,
      { ...child, spanId: '3', operation: 'IGNORE_PREVIOUS', startOffsetUs: 30 },
    ],
  });
  expect(result?.uncoveredUs).toBe(30);
  expect(result?.earliest.spanId).toBe('2');
  expect(JSON.stringify(result)).not.toContain('IGNORE_PREVIOUS');
});
