// 后端 DTO 的 TS 镜像(无 OpenAPI codegen:网关/多模块 record 未出统一 spec)。
// 字段名对齐 Java record;改契约时同步 recsys-common / recsys-advertiser / recsys-ad-common。

// ===== 在线推荐 / 搜索 =====
export interface RecommendItem {
  itemId: number;
  score: number;
  recallFrom: string[];
  reason: string;
  exposureId?: string | null;
}
export interface RecommendResponse {
  userId: number;
  scene: string;
  items: RecommendItem[];
  traceId: string;
  explain?: RecommendExplain | null; // 仅 explain=true 请求返回;否则 null
}

// ===== 在线链路 explain(?explain=true 时后端返回的真实逐阶段计数 / 打分分解) =====
export interface FunnelStageCount {
  name: string; // recall/filter/preRank/rank/fusion/rerank
  in: number;
  out: number;
}
export interface ChannelRecall {
  channel: string;
  rawCount: number; // 去重前该路原始召回条数
}
export interface ChannelContribution {
  channel: string;
  count: number; // 去重后该路对候选池的贡献条数
}
export interface ScoreBreakdown {
  rNorm: number;
  rankScore: number;
  ftrl: number;
  bandit: number;
  base: number;
  boost: number;
  persBoost: number;
  debias: number;
  finalScore: number;
}
export interface RecommendExplain {
  execution?: {
    version: string;
    assigned: string;
    effective: string;
    requested: string;
    served: string;
    reason: string;
    artifact?: string;
    rerank: string;
    terms: string[];
  };
  stages: FunnelStageCount[];
  channelRecall: ChannelRecall[];
  channelContribution: ChannelContribution[];
  scores: Record<string, ScoreBreakdown>; // itemId(字符串键) → 打分分解
}

// ===== 物料元数据(/api/console/items,把裸 #itemId 显示成真实标题/类目) =====
export interface ItemMeta {
  itemId: number;
  title: string;
  category: string;
  tags: string[];
}

// ===== 搜索广告 =====
export type AdChannel = 'KW_EXACT' | 'KW_BROAD' | 'SEMANTIC_AD' | 'U2A' | 'HOT_AD';
export interface SponsoredAd {
  adId: number | string;
  itemId: number;
  advertiserId: number | string;
  adIdText?: string;
  advertiserIdText?: string;
  creativeIdText?: string;
  bidwordId: number;
  title: string;
  channel: AdChannel;
  bid: number;
  quality: number;
  relevance: number;
  pctr: number;
  pctrCalibrated: number;
  ecpm: number;
  chargedPrice: number;
  position: number;
  creativeId: number | string;
  bidType: string; // CPC/OCPC/CPM/OCPM/CPA
}
export interface SearchAdsResponse {
  userId: number;
  query: string;
  requestId: string;
  ads: SponsoredAd[];
  traceId: string;
}

// ===== 混排 Feed =====
export interface FeedEntry {
  itemIdText?: string;
  adIdText?: string;
  ad: boolean;
  itemId: number;
  adId: number;
  position: number;
  score: number;
  reason: string;
  recallFrom: string[];
}
export interface BlendedFeedResponse {
  mix?: { state: string; beforeCap: number; afterCap: number; titles: Record<string, string> };
  userId: number;
  query: string;
  requestId: string;
  entries: FeedEntry[];
  traceId: string;
}

// ===== Query 理解 =====
export interface TermWeight {
  term: string;
  weight: number;
}
export interface CategoryScore {
  category: string;
  score: number;
}
export interface StructuredQuery {
  evidence?: { sources: string[]; vectorMicros: number | null; vectorState: string };
  raw: string;
  normalized: string;
  terms: TermWeight[];
  intents: CategoryScore[];
  rewrites: string[];
  embedding: number[] | null;
  hasEmbedding?: boolean;
}

// ===== 行为上报 =====
export type ActionType = 'IMPRESSION' | 'CLICK' | 'LIKE' | 'PLAY' | 'RATING';
export interface BehaviorEvent {
  userId: number;
  itemId: number;
  action: ActionType;
  value: number;
  scene: string;
  bucket?: string | null;
  ts: number;
  exposureId?: string | null;
}

// ===== 实验管理 =====
export interface ExperimentLayer {
  salt?: string;
  /** 生效开关:Redis 覆盖优先,缺省 true */
  enabled?: boolean;
  variants: Record<string, number>;
}
export interface ExperimentSnapshot {
  staticEnabled: boolean;
  /** 生效全局开关:覆盖优先,否则等于 staticEnabled */
  enabled?: boolean;
  staticLayers: Record<string, ExperimentLayer>;
  overrides: Record<string, unknown>;
}
export interface ExperimentWriteResult {
  ok: boolean;
  code?: string;
  reason?: string;
  field?: string;
  value?: string;
  cleared?: boolean;
}

// ===== 广告主后台 =====
export interface AdvertiserView {
  advertiserId: string;
  name: string;
  dailyBudget: number;
  status: string;
  spentToday: number | null;
  remainingBudget: number | null;
}
export interface AdvertiserUpsert {
  name: string;
  dailyBudget?: number | null;
  status?: string | null;
}

export interface BidwordView {
  id: string;
  adId: string;
  keyword: string;
  matchType: string;
  bid: number;
  bidMode: string;
}
export interface BidwordUpsert {
  keyword: string;
  matchType?: string; // EXACT/PHRASE/BROAD
  bid?: number | null;
  bidMode?: string; // CPC/oCPC/oCPM
}

export interface CreativeView {
  creativeId: string;
  adId: string;
  title: string;
  landingUrl: string;
  status: string;
}
export interface CreativeUpsert {
  title: string;
  landingUrl?: string;
  status?: 'active' | 'paused';
}

export interface AdView {
  reviewVersion?: string;
  history?: { version: string; at: string; decision: string; reason: string | null }[];
  adId: string;
  advertiserId: string;
  itemId: string;
  title: string;
  landingUrl: string;
  qualityScore: number;
  status: string;
  optimizationType: string;
  targetCpa?: number | null;
  audienceId?: string | null;
  hasEmbedding: boolean;
  bidwords: BidwordView[];
  creatives: CreativeView[];
  reviewStatus?: string | null;
  reviewReason?: string | null;
}
export type BillingType = 'CPC' | 'OCPC' | 'CPM' | 'OCPM' | 'CPA';
export interface AdUpsert {
  itemId?: string | null;
  title: string;
  landingUrl?: string;
  qualityScore?: number | null;
  status?: string;
  optimizationType?: BillingType | string;
  targetCpa?: number | null;
  audienceId?: string | null;
  bidwords?: BidwordUpsert[];
}

export interface AdReportRow {
  adId: string;
  title: string;
  impressions: number;
  clicks: number;
  conversions: number;
  spend: number;
  ctr: number;
  cvr: number;
  ecpm: number;
}

export interface AdvertiserPermissions {
  createAdvertiser: boolean;
  reviewAds: boolean;
  editAds: boolean;
  manageAdvertiser: boolean;
}

// ===== 离线报表(recsys-web 的 /api/console/report)=====
export type ReportCategory =
  'eval' | 'ab-report' | 'ad-report' | 'data-quality' | 'ad-quality' | 'other';
export interface ReportFileInfo {
  category: ReportCategory;
  fileName: string;
  timestamp: string;
  sizeBytes: number;
  modifiedAt: number;
}
export interface ReportTable {
  fileName: string;
  category: ReportCategory;
  columns: string[];
  rows: string[][];
}

// ===== 系统总览(recsys-console 的 /api/console/system)=====
export interface SystemModule {
  name: string;
  type: 'frontend' | 'app' | 'job' | 'lib' | string;
  description: string;
  port?: number | null;
  grpcPort?: number | null;
  gatewayPrefixes: string[];
  dependencies: string[];
  runnable: boolean;
  frontendPath?: string | null;
}

export interface SystemLink {
  name: string;
  description: string;
  steps: string[];
  frontendPath?: string | null;
}

export interface SystemApiEndpoint {
  method: string;
  path: string;
  service: string;
  description: string;
  frontendPath?: string | null;
}

export interface SystemCommandItem {
  label: string;
  command: string;
}

export interface SystemCommandGroup {
  name: string;
  items: SystemCommandItem[];
}

export interface ServiceHealth {
  service: string;
  name: string;
  kind: string;
  url?: string | null;
  status: string;
  message: string;
  checkedAt: number;
}

export interface SystemOverview {
  projectName: string;
  description: string;
  stack: string;
  modules: SystemModule[];
  links: SystemLink[];
  apis: SystemApiEndpoint[];
  commands: SystemCommandGroup[];
}

// 来自 Prometheus 的真实实时指标(/api/console/system/metrics);观测栈未起时 available=false、各值为 null。
export interface SystemMetrics {
  available: boolean;
  source: string;
  message: string;
  recommendP99Ms: number | null;
  recommendAvgMs: number | null;
  recommendQps: number | null;
  adP99Ms: number | null;
  checkedAt: number;
}

export interface SystemJobStatus {
  name: string;
  status: string;
  updatedAt: string | null;
  detail: string | null;
  raw: string | null;
  code?: string | null;
}
export interface SystemOps {
  redisAvailable: boolean;
  message: string | null;
  tuning: Record<string, string>;
  jobs: SystemJobStatus[];
  code?: string | null;
}

// ===== 用户360(/api/console/user/{id}) =====
export interface UserBehaviorRow {
  itemId: number;
  action: string;
  ts: number;
  bucket: string | null;
  position: number | null;
  scene: string | null;
  value: number | null;
}
export interface UserStats {
  totalInteractions: number | null;
  actionCounts: Record<string, number>;
  distinctCategories: number | null;
  bucketsSeen: string[];
}
export interface UserRealtime {
  available: boolean;
  rtCategoryPrefs: Record<string, number>;
  recentSeqItems: number[];
  recCached: boolean | null;
  seenCount: number | null;
}
export type UserProfileSection =
  'profile' | 'embedding' | 'actions' | 'categories' | 'buckets' | 'recent' | 'realtime';

export interface UserProfileView {
  userId: number;
  exists: boolean | null;
  profileJson: string | null;
  profileUpdatedAt: number | null;
  hasEmbedding: boolean | null;
  stats: UserStats;
  recentBehavior: UserBehaviorRow[];
  realtime: UserRealtime;
  errors?: Partial<Record<UserProfileSection, string>>;
}

// ===== 一键诊断(/api/console/diagnosis) =====
export interface DiagnosisCheck {
  key: string;
  name: string;
  status: string; // PASS / WARN / FAIL / INFO
  detail: string;
}
export interface DiagnosisReport {
  overall: string; // PASS / WARN / FAIL
  checks: DiagnosisCheck[];
  checkedAt: number;
}

// ===== 告警面板(/api/console/alerts) =====
export interface AlertItem {
  level: string; // INFO / WARN / ERROR
  source: string;
  message: string;
  ts: number;
}
