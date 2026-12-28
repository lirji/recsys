import { http } from './client';
import { array, object, oneOf, text, timestamp } from './contract';
import type { AlertItem } from './types';

export const alertLevels = ['ERROR', 'WARN', 'INFO'] as const;
export type AlertLevel = (typeof alertLevels)[number];
export const alertSources = ['service', 'latency', 'data-quality'] as const;
export type AlertSource = (typeof alertSources)[number];
export const sourceNames = {
  service: '服务健康',
  latency: '链路延迟',
  'data-quality': '数据质量',
} as const;
export function sourceFilter(value: string | null) {
  return alertSources.find((source) => source === value);
}
export function levelFilter(value: string | null) {
  return alertLevels.find((level) => level === value);
}
export function parseAlerts(data: unknown) {
  return array(data, 1000).map((item) => {
    const row = object(item);
    return {
      level: oneOf(row.level, alertLevels),
      source: oneOf(row.source, alertSources),
      message: text(row.message, 4096),
      ts: timestamp(row.ts),
    };
  });
}
export async function getAlerts(signal?: AbortSignal) {
  const { data } = await http.get<unknown>('/api/console/alerts', {
    signal,
    headers: { 'Cache-Control': 'no-cache' },
  });
  return parseAlerts(data);
}

// 同源可有多条，没有事件号时只对比每个来源、级别的计数，不按文案或时间推断认领和恢复。
export function alertChanges(previous: AlertItem[], current: AlertItem[]) {
  return alertSources
    .flatMap((source) =>
      alertLevels.map((level) => {
        const count = (rows: AlertItem[]) =>
          rows.filter((row) => row.level === level && row.source === source).length;
        return { source, level, before: count(previous), after: count(current) };
      }),
    )
    .filter(({ before, after }) => before !== after);
}
