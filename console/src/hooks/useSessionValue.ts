import { useCallback, useState, type SetStateAction } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { exposureEpoch } from '../exposure/identity';

// 和页面请求使用相同的内存缓存和撤权边界。迟到回调不能重新创建旧身份的数据。
export function useSessionValue<T>(name: string, initial: T) {
  const client = useQueryClient();
  const [epoch] = useState(exposureEpoch);
  const key = ['session', epoch, name];
  const { data } = useQuery<{ value: T }>({
    queryKey: key,
    enabled: false,
    gcTime: 30 * 60 * 1000,
    queryFn: () => ({ value: initial }),
  });
  const set = useCallback(
    (next: SetStateAction<T>) => {
      if (epoch !== exposureEpoch()) return;
      client.setQueryData<{ value: T }>(['session', epoch, name], (prev) => ({
        value:
          typeof next === 'function'
            ? (next as (value: T) => T)(prev ? prev.value : initial)
            : next,
      }));
    },
    [epoch, name, client, initial],
  );
  return [data ? data.value : initial, set] as const;
}
