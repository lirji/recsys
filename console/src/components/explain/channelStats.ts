import type { RecommendExplain, RecommendItem } from '../../api/types';

// 逐召回通道的三级计数:原始召回 → 去重贡献 → 最终存活。
export interface ChannelStat {
  channel: string;
  rawCount: number | null; // 去重前该路原始召回条数(来自 explain.channelRecall)
  contribution: number | null; // 去重后对候选池的贡献条数(来自 explain.channelContribution)
  survived: number; // 最终结果里由该路命中的 item 数(数 final items 的 recallFrom)
}

/**
 * 纯函数:把 explain 的逐路计数 + final items 的 recallFrom 归约成逐通道统计。
 * - rawCount 取 channelRecall、contribution 取 channelContribution、survived 数 final items 中 recallFrom 含该路者。
 * - 通道全集 = 三者并集(某路可能召回了但一条都没存活,仍要出现在表里)。
 * - 排序:rawCount 降序,其次 survived 降序,再按通道名稳定排序。
 * 诚实口径:explain 只给逐路计数,不给各路完整原始 item 列表 —— 故未存活明细无法逐条还原,不虚构。
 */
export function deriveChannelStats(
  explain: RecommendExplain | null | undefined,
  items: RecommendItem[],
): ChannelStat[] {
  const raw = new Map<string, number>();
  const contrib = new Map<string, number>();
  const survived = new Map<string, number>();
  explain?.channelRecall?.forEach((c) => raw.set(c.channel, c.rawCount));
  explain?.channelContribution?.forEach((c) => contrib.set(c.channel, c.count));
  items.forEach((it) => {
    new Set(it.recallFrom).forEach((ch) => survived.set(ch, (survived.get(ch) ?? 0) + 1));
  });
  const channels = new Set<string>([...raw.keys(), ...contrib.keys(), ...survived.keys()]);
  return Array.from(channels)
    .map((channel) => ({
      channel,
      rawCount: raw.get(channel) ?? null,
      contribution: contrib.get(channel) ?? null,
      survived: survived.get(channel) ?? 0,
    }))
    .sort(
      (a, b) =>
        (b.rawCount ?? -1) - (a.rawCount ?? -1) ||
        b.survived - a.survived ||
        a.channel.localeCompare(b.channel),
    );
}
