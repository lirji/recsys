/** 全站 React Query key 工厂:读侧与失效共用,避免散落字符串漂移。 */
export const queryKeys = {
  recommend: (p: unknown) => ['recommend', p] as const,
  search: (p: unknown) => ['search', p] as const,
  searchAds: (p: unknown) => ['search-ads', p] as const,
  feed: (p: unknown) => ['feed', p] as const,
  queryParse: (p: unknown) => ['query-parse', p] as const,
  recallLab: (p: unknown) => ['recall-lab', p] as const,
  experiment: () => ['experiment'] as const,
  advertisers: () => ['advertisers'] as const,
  advertiser: (id: string) => ['advertiser', id] as const,
  ads: (advertiserId: string) => ['ads', advertiserId] as const,
  ad: (id: string) => ['ad', id] as const,
  user360: (userId: number) => ['user360', userId] as const,
  interests: (userId: number) => ['interests', userId] as const,
  reportIndex: () => ['report-index'] as const,
  reportFile: (name: string) => ['report-file', name] as const,
  systemOps: () => ['system-ops'] as const,
};
