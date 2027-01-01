import { http } from '../../api/client';
import { useQuery } from '@tanstack/react-query';
import { exposureEpoch } from '../../exposure/identity';

export type Filter = Record<string, string>;
export type Row = Record<string, string> & { id: string };
export interface Page {
  items: Row[];
  nextCursor?: string;
  asOf: string;
  source: string;
  coverage: string;
  batch: string;
}
export interface Access {
  areas: string[];
  jobs: string[];
  manage: boolean;
}
export const root = '/api/console/';
export function useRead<T>(path: string, params: Filter = {}, body?: object, enabled = true) {
  return useQuery<T>({
    queryKey: ['business', exposureEpoch(), path, params, body],
    enabled,
    retry: false,
    staleTime: 0,
    refetchOnWindowFocus: false,
    queryFn: async ({ signal }) =>
      (
        await http.request<T>({
          url: root + path,
          method: body ? 'POST' : 'GET',
          params,
          data: body,
          signal,
        })
      ).data,
  });
}
