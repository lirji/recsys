import { useSessionValue } from './useSessionValue';
import { useCallback, useState } from 'react';
import { redactExposureSecrets } from '../exposure/redact';

// 每个调试台一份内存请求历史栈(最新在前)。每次成功请求 push 一条 {参数, 响应, 时间, 耗时},
// 供「历史抽屉」重跑 + 选两条做 A/B 对比。刷新即清空(内存,不落盘,避免响应体膨胀 storage)。
export interface HistoryEntry<P = unknown, D = unknown> {
  id: string;
  ts: number;
  durationMs: number;
  params: P;
  data: D;
}

export function useRequestHistory<P, D>(max = 20, scope?: string) {
  const [instance] = useState(() => crypto.randomUUID());
  const key = 'history:' + (scope ?? instance);
  const [entries, setEntries] = useSessionValue<HistoryEntry<P, D>[]>(key, []);
  // 选中做对比的条目 id(最多 2 条)。
  const [selected, setSelected] = useSessionValue<string[]>(key + ':selected', []);

  const push = useCallback(
    (params: P, data: D, durationMs: number) => {
      const e: HistoryEntry<P, D> = {
        id: crypto.randomUUID(),
        ts: Date.now(),
        durationMs,
        params: redactExposureSecrets(params),
        data: redactExposureSecrets(data),
      };
      setEntries((prev) => [e, ...prev].slice(0, max));
    },
    [max, setEntries],
  );

  const live = selected.filter((id) => entries.some((entry) => entry.id === id));
  const toggleSelect = useCallback(
    (id: string) => {
      setSelected((prev) => {
        prev = prev.filter((key) => entries.some((e) => e.id === key));
        if (prev.includes(id)) return prev.filter((x) => x !== id);
        // 只保留最近选中的 2 条(FIFO 淘汰最早那条)。
        return [...prev, id].slice(-2);
      });
    },
    [entries, setSelected],
  );

  const clear = useCallback(() => {
    setEntries([]);
    setSelected([]);
  }, [setEntries, setSelected]);

  return { entries, push, clear, selected: live, toggleSelect };
}
