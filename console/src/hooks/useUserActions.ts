import { useQuery } from '@tanstack/react-query';
import { http } from '../api/client';

export function useUserActions(userId: number, enabled = true) {
  const query = useQuery({
    queryKey: ['user-actions', userId],
    enabled: enabled && Number.isSafeInteger(userId) && userId > 0,
    retry: false,
    gcTime: 0,
    staleTime: 0,
    queryFn: async ({ signal }) => {
      const { data } = await http.get('/api/user/' + userId + '/permissions', { signal });
      return {
        report: data?.userId === String(userId) && data.report === true,
        editInterests: data?.userId === String(userId) && data.editInterests === true,
      };
    },
  });
  return enabled && query.isSuccess && !query.isFetching ? query.data : undefined;
}
