import { forwardObservation } from './observations';
import { ClientError } from './errors';
import { http } from './client';
import type { RecommendResponse } from './types';

// 错用户或错场景的结果不能进入展示、历史、对比及行为回传。
function checked(data: RecommendResponse, userId: number, scene?: string) {
  if (
    !Number.isSafeInteger(userId) ||
    userId <= 0 ||
    data?.userId !== userId ||
    typeof data.scene !== 'string' ||
    !data.scene.trim() ||
    (scene && data.scene !== scene) ||
    !Array.isArray(data.items)
  )
    throw forwardObservation(data, new ClientError('CONSOLE_USER_DATA_UNAVAILABLE'));
  return forwardObservation(data, {
    ...data,
    items: data.items.map((item) =>
      Number.isSafeInteger(item.itemId) && item.itemId > 0 ? item : { ...item, itemId: NaN },
    ),
  });
}

export async function getRecommend(p: {
  userId: number;
  size: number;
  scene?: string;
  q?: string;
  explain?: boolean;
  // 策略对比台调试参数:强制走指定 rank/rerank 策略或召回路(CSV),绕过实验分桶。留空则常规链路。
  rankStrategy?: string;
  rerankStrategy?: string;
  recallChannels?: string;
}): Promise<RecommendResponse> {
  const { data } = await http.get<RecommendResponse>('/api/recommend', {
    params: {
      userId: p.userId,
      size: p.size,
      scene: p.scene || undefined,
      q: p.q || undefined,
      explain: p.explain || undefined,
      rankStrategy: p.rankStrategy || undefined,
      rerankStrategy: p.rerankStrategy || undefined,
      recallChannels: p.recallChannels || undefined,
    },
  });
  return checked(data, p.userId, p.scene);
}

export async function getSearch(p: {
  q: string;
  userId: number;
  size: number;
  explain?: boolean;
}): Promise<RecommendResponse> {
  const { data } = await http.get<RecommendResponse>('/api/search', {
    params: { q: p.q, userId: p.userId, size: p.size, explain: p.explain || undefined },
  });
  return checked(data, p.userId, 'search');
}
