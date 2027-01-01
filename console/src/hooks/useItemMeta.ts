import { useMemo } from 'react';
import { useQuery } from '@tanstack/react-query';
import { getItems } from '../api/items';

export function useItemMeta(ids: number[]) {
  const unique = Array.from(new Set(ids.filter((id) => Number.isSafeInteger(id) && id > 0))).sort(
    (a, b) => a - b,
  );
  const query = useQuery({
    queryKey: ['itemMeta', unique],
    queryFn: async ({ signal }) => {
      // ItemController 最多返回 200 个 ID。按批串行，避免大集合被无声截断。
      const rows = [];
      for (let i = 0; i < unique.length; i += 200) {
        signal.throwIfAborted();
        rows.push(...(await getItems(unique.slice(i, i + 200))));
      }
      return rows;
    },
    enabled: unique.length > 0,
    staleTime: Infinity,
    retry: false,
  });
  const lookup = useMemo(() => {
    const byId = new Map(query.data?.map((row) => [row.itemId, row]));
    return (id: number) => byId.get(id);
  }, [query.data]);
  return {
    lookup,
    loading: query.isFetching,
    error: query.isError,
    retry: query.refetch,
    missing: query.isSuccess ? unique.filter((id) => !lookup(id)?.title).length : 0,
  };
}
