import { ClientError } from './errors';
import { http } from './client';

export interface InterestsResp {
  userId: number;
  categories: string[];
  ok?: boolean;
}

function valid(data: InterestsResp | undefined, userId: number) {
  return (
    data?.userId === userId &&
    Number.isSafeInteger(userId) &&
    userId > 0 &&
    Array.isArray(data.categories) &&
    data.categories.every((c) => typeof c === 'string')
  );
}

export function sameInterests(a: string[], b: string[]) {
  return a.length === b.length && a.every((v, i) => v === b[i]);
}

export async function getInterests(userId: number): Promise<InterestsResp> {
  const { data } = await http.get<InterestsResp>(`/api/user/${userId}/interests`);
  if (!valid(data, userId)) throw new ClientError('USER_INTEREST_QUERY_FAILED');
  return data;
}

export async function saveInterests(userId: number, categories: string[]): Promise<InterestsResp> {
  const { data } = await http.post<InterestsResp>(`/api/user/${userId}/interests`, categories);
  if (!valid(data, userId) || data.ok !== true || !sameInterests(categories, data.categories))
    throw new ClientError('USER_INTEREST_WRITE_RESULT_UNKNOWN');
  return data;
}
