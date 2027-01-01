package com.recsys.recengine;

import com.recsys.recengine.personal.PersonalRanking;
import com.recsys.recengine.personal.ObjectivePilot;
import com.recsys.common.dto.RecommendExplain;
import com.recsys.common.dto.RecommendItem;
import com.recsys.common.dto.RecommendRequest;
import com.recsys.common.dto.RecommendResponse;
import com.recsys.common.query.QueryUnderstandingService;
import com.recsys.common.query.StructuredQuery;
import com.recsys.common.query.TermWeight;
import com.recsys.common.rank.RankedItem;
import com.recsys.common.recall.RecallChannel;
import com.recsys.common.recall.RecallContext;
import com.recsys.common.recall.RecallExplain;
import com.recsys.common.recall.RecallItem;
import com.recsys.common.recall.RecallService;
import com.recsys.recengine.content.ContentGateway;
import com.recsys.content.Item;
import com.recsys.rank.PreRankService;
import com.recsys.rank.RankRouter;
import com.recsys.recengine.coldstart.ColdStartDetector;
import com.recsys.recall.channel.SemanticRecaller;
import com.recsys.recengine.experiment.ExperimentDecision;
import com.recsys.recengine.experiment.ExperimentService;
import com.recsys.recengine.experiment.ExposureLogger;
import com.recsys.recengine.filter.SeenItemsFilter;
import com.recsys.recengine.rerank.RerankCandidate;
import com.recsys.recengine.rerank.RerankInput;
import com.recsys.recengine.rerank.RerankRouter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * 推荐编排:召回 → 排序 → 融合 → 重排 → 曝光埋点。对应 docs/02 §6 时序。
 *
 * <p>分层 A/B 是骨架:{@link ExperimentService} 为每个用户在 recall/rank/rerank 三层独立分桶,
 * 决定本次启用哪些召回路、用哪个排序策略、用哪个重排策略;{@link ColdStartDetector} 命中时
 * 覆盖 recall/rerank 两层为探索配置。仅普通交付经 {@link ExposureLogger} 带分桶落库,供算分桶 CTR。
 *
 * <p>M1 说明:在线特征稀疏,排序分可能趋 0,最终分由"召回分 + 排序分"融合(权重见融合配置)。
 */
@Service
@EnableConfigurationProperties(RecEngineProperties.class)
public class RecommendOrchestrator {
    @org.springframework.beans.factory.annotation.Value("${recsys.business.delivery-guard:false}")
    private boolean guardCatalog;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.recsys.content.persistence.mapper.BusinessMapper catalog;

    private static final Logger log = LoggerFactory.getLogger(RecommendOrchestrator.class);

    private final RecallService recallService;
    @org.springframework.beans.factory.annotation.Value("${recsys.operations.enabled:false}")
    private boolean operations;
    private final RankRouter rankRouter;
    private final PreRankService preRankService;
    private final ContentGateway contentGateway;
    private final RecCache recCache;
    // 新口径或特征试点旁路旧结果缓存，防止以同一个实验版本命中另一代结果。
    private com.recsys.recengine.experiment.ServingWindow servingWindow;

    /** 仅显式部署准入时采集，不改变默认排序、缓存或曝光路径。 */
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void observe(com.recsys.recengine.experiment.ServingWindow window) { servingWindow=window; }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private SemanticRecaller semantic;

    private com.recsys.recall.RecentVectorSource recentVectors;

    /** 仅显式启用时接入，旧部署不增加数据库读取。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void recentVectors(com.recsys.recall.RecentVectorSource source) { this.recentVectors = source; }

    private boolean isolatedInputs;
    private String snapshotNamespace;
    private final CandidateFlights flights=new CandidateFlights(128,32);

    @org.springframework.beans.factory.annotation.Autowired
    void selectInputs(@org.springframework.beans.factory.annotation.Value("${recsys.feature.release:}") String release,
                      @org.springframework.beans.factory.annotation.Value("${recsys.feedback.policy:legacy}") String policy,
                      @org.springframework.beans.factory.annotation.Value("${recsys.cache.snapshot-namespace:}") String namespace,
                      @org.springframework.beans.factory.annotation.Value("${recsys.integration.scope:}") String scope,
                      java.util.Optional<com.recsys.recall.PublishedVectorIndex> vectors,
                      java.util.Optional<com.recsys.recall.PublishedRecall> recall,
                      org.springframework.beans.factory.ObjectProvider<org.springframework.data.redis.core.StringRedisTemplate> redis) {
        // 对同时发布的多源输入做交叉核验，即使单个清单均合法也不能让不同范围的物品编号相遇。
        if (!release.isEmpty() && (vectors.isPresent() || recall.isPresent())) {
            var selected = com.recsys.common.constant.FeatureRelease.parse(release);
            String manifest = redis.getObject().opsForValue().get(selected.manifest());
            if (!com.recsys.common.constant.FeatureRelease.validManifest(manifest)) {
                throw new IllegalStateException("特征版本不可读");
            }
            String[] parts = manifest.split("[|]");
            if (vectors.filter(v -> !selected.scope().equals(v.revision().scope())
                    || !parts[1].equals(v.revision().dataset())
                    || Long.parseLong(parts[2]) != v.revision().cutoffSeconds()).isPresent()
                    || recall.filter(r -> !selected.scope().equals(r.artifacts().scope())
                    || !parts[1].equals(r.artifacts().dataset())).isPresent()) {
                throw new IllegalStateException("特征与召回来源、范围或时间不一致");
            }
        }
        if(props.getCache().isFeedbackGenerations() && (namespace.isEmpty() || !props.getFilter().isSeenEnabled()
                || !com.recsys.common.behavior.LegacyDelivery.validScope(scope))) {
            throw new IllegalStateException("反馈代缓存需要独立范围、命名空间和已看过滤");
        }
        if(props.getCache().isStrictFreshness() && !props.getFilter().isSeenEnabled()) {
            throw new IllegalStateException("严格新鲜度必须启用已看过滤");
        }
        if (!namespace.isEmpty()) {
            if (!namespace.matches("[a-zA-Z0-9_-]{1,64}")) throw new IllegalArgumentException("缓存范围格式不合法");
            snapshotNamespace = namespace + "/" + (props.getCache().isFeedbackGenerations()?"generation/"+scope+"/":"") + policy + "/" + release
                    + vectors.map(index -> "/vector/" + index.revision().version()).orElse("")
                    + recall.map(index -> "/recall/" + index.artifacts().digest()).orElse("");
        }
        isolatedInputs = recall.isPresent() || vectors.isPresent() || !release.isEmpty() || !"legacy".equals(policy);
    }
    private final RecEngineProperties props;
    private final ExperimentService experimentService;
    private final RerankRouter rerankRouter;
    private final ExposureLogger exposureLogger;
    private String reliableDeliveryScope;

    /** 在装配阶段固定兼容曝光来源。未计算出交付之前不接触曝光记录器。 */
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    public void deliverySource(com.recsys.recengine.legacy.LegacyDeliveryStore store) {
        reliableDeliveryScope=store.scope();
    }
    private final ColdStartDetector coldStartDetector;
    private final SeenItemsFilter seenItemsFilter;
    private final QueryUnderstandingService queryService;
    private final PersonalizationScorer personalizationScorer;
    private final RecScoreCalibrator recScoreCalibrator;
    private final FtrlScorer ftrlScorer;
    private final BanditScorer banditScorer;
    private final DynamicTuningService tuning;
    private final MeterRegistry meterRegistry;
    private final ShadowRankRunner shadowRankRunner;
    private final TraceIds traceIds;

    public RecommendOrchestrator(RecallService recallService,
                                 RankRouter rankRouter,
                                 PreRankService preRankService,
                                 ShadowRankRunner shadowRankRunner,
                                 ContentGateway contentGateway,
                                 RecCache recCache,
                                 RecEngineProperties props,
                                 ExperimentService experimentService,
                                 RerankRouter rerankRouter,
                                 ExposureLogger exposureLogger,
                                 ColdStartDetector coldStartDetector,
                                 SeenItemsFilter seenItemsFilter,
                                 QueryUnderstandingService queryService,
                                 PersonalizationScorer personalizationScorer,
                                 RecScoreCalibrator recScoreCalibrator,
                                 FtrlScorer ftrlScorer,
                                 BanditScorer banditScorer,
                                 DynamicTuningService tuning,
                                 TraceIds traceIds,
                                 MeterRegistry meterRegistry) {
        this.recallService = recallService;
        this.rankRouter = rankRouter;
        this.preRankService = preRankService;
        this.shadowRankRunner = shadowRankRunner;
        this.contentGateway = contentGateway;
        this.recCache = recCache;
        this.props = props;
        this.experimentService = experimentService;
        this.rerankRouter = rerankRouter;
        this.exposureLogger = exposureLogger;
        this.coldStartDetector = coldStartDetector;
        this.seenItemsFilter = seenItemsFilter;
        this.queryService = queryService;
        this.personalizationScorer = personalizationScorer;
        this.recScoreCalibrator = recScoreCalibrator;
        this.ftrlScorer = ftrlScorer;
        this.banditScorer = banditScorer;
        this.tuning = tuning;
        this.traceIds = traceIds;
        this.meterRegistry = meterRegistry;
    }

    /** 兼容入口:不带 explain。既有调用点(FeedOrchestrator 等)零改动。 */
    public RecommendResponse recommend(RecommendRequest req) {
        return recommend(req, false);
    }

    /**
     * 推荐编排主流程。{@code explain=true} 时额外收集逐阶段候选数 / 去重前每路原始召回数 /
     * 去重后每路贡献 / 每条打分分解,填进 {@link RecommendExplain} 随响应返回;并**旁路结果缓存**
     * (读写都跳过),避免 explain 载荷污染普通请求缓存。热路径(explain=false)零额外分配。
     */
    public RecommendResponse recommend(RecommendRequest req, boolean explain) {
        return recommend(req, explain, null);
    }

    /**
     * 带策略覆盖的编排入口(策略对比台):{@code override} 非空时,强制本次请求用指定 rank/rerank 策略或召回路,
     * 绕过按 userId 的实验分桶,并跳过冷启动覆盖 —— 使同一用户下切换策略的对比结果确定、可复现。
     * override 为 null 时与常规 {@link #recommend(RecommendRequest, boolean)} 完全等价。
     */
    public RecommendResponse recommend(RecommendRequest req, boolean explain, StrategyOverride override) {
        return compute(req, explain, override, true).response();
    }

    /** 自然 sandbox 只求候选；返回结果不触发旧曝光表、归因 Redis 键或曝光分母。 */
    public NaturalCandidates naturalCandidates(RecommendRequest req) {
        return compute(req, false, null, false);
    }

    /** 受权交付在同一计算内携带实际排序证据，旧测试交付继续允许无证据的二参构造。 */
    public record NaturalCandidates(RecommendResponse response, String bucket, String version, RankRouter.Decision scoring,
                                    ObjectivePilot.Decision objectives) {
        public NaturalCandidates(RecommendResponse response,String bucket,String version,RankRouter.Decision scoring) {
            this(response,bucket,version,scoring,null);
        }
        public NaturalCandidates(RecommendResponse response,String bucket) { this(response,bucket,null,null); }
    }

    /** 本人请求必须指定从版本权威读取的版本，旁路旧缓存、曝光写入和影子任务。 */
    public NaturalCandidates personalCandidates(RecommendRequest req,String version,PersonalRanking personal) {
        if(version==null || version.isBlank() || personal==null || personal.preferences().userId()!=req.userId()) {
            throw new IllegalArgumentException("本人候选缺少版本或授权");
        }
        return compute(req,false,null,false,version,personal);
    }

    /** 混排续办使用已持久化的分桶版本。 */
    public NaturalCandidates naturalCandidates(RecommendRequest req,String version) {
        return compute(req,false,null,false,version);
    }

    private NaturalCandidates compute(RecommendRequest req, boolean explain, StrategyOverride override, boolean legacyExposure) {
        return compute(req,explain,override,legacyExposure,null);
    }

    private NaturalCandidates compute(RecommendRequest req,boolean explain,StrategyOverride override,boolean legacyExposure,String version) {
        return compute(req,explain,override,legacyExposure,version,null);
    }

    private NaturalCandidates compute(RecommendRequest req,boolean explain,StrategyOverride override,boolean legacyExposure,
                                      String version,PersonalRanking personal) {
        var frozen=experimentService.freeze(version);
        if(frozen==null) frozen=experimentService;
        String cacheVersion=frozen.pinnedVersion();
        if(personal!=null && !version.equals(cacheVersion)) throw new IllegalStateException("本人交付实验版本不符");
        // traceId 取 OTel 当前 span 的 traceId(与结构化日志 %X{traceId} / Tempo 一致),前端可据此在 Tempo 钻取链路;
        // 无活动 span 时回退短 UUID。见 TraceIds。
        String traceId = traceIds.current();
        // explain 收集器:非 explain 时全为 null,后续均 if(explain) 守卫,热路径无额外开销。
        // 旧接口的异常降级、已看读取保持不变。解释和策略试跑没有签发、记账或影子执行权。
        boolean preview = explain || override != null;
        boolean issue = legacyExposure && !preview;
        boolean measured = servingWindow != null && !preview;
        RecallExplain recallExplain = explain || measured ? new RecallExplain() : null;
        List<RecommendExplain.Stage> explainStages = explain ? new ArrayList<>() : null;
        Map<Long, RecommendExplain.ScoreBreakdown> explainScores = explain ? new LinkedHashMap<>() : null;
        // 观测:整条编排耗时(P99 是核心 SLA 指标),tag 区分排序策略/冷启动/结果状态
        Timer.Sample sample = Timer.start(meterRegistry);
        String rankTag = "na";
        boolean coldTag = false;
        String outcome = "ok";
        CandidateFlights.Ticket ticket=null;
        try {
            // 结构化日志:把业务上下文放 MDC(traceId/spanId 由 micrometer-tracing 自动注入);finally 清理
            org.slf4j.MDC.put("userId", String.valueOf(req.userId()));
            org.slf4j.MDC.put("scene", req.scene() == null ? "" : req.scene());
            // 查询、策略对比和解释既不能借用普通结果，也不能回写。版本只取本次冻结值。
            String deliveryScope=issue?reliableDeliveryScope:null;
            boolean capture = issue && (deliveryScope!=null || !req.hasQuery()
                    && rankRouter.evidenceEnabled());
            // 行为变化和自然过期都会改变实时画像，因此该路径不读写旧结果缓存。
            boolean live = recentVectors != null && legacyExposure && personal == null && override == null;
            RecCache.Scope scope = !live && personal==null && (!isolatedInputs || snapshotNamespace != null) && !capture && !req.hasQuery() && !explain && override == null
                    && props.getCache().accepts(req.size(), req.scene())
                    ? new RecCache.Scope(req.userId(), req.scene(), req.size(), cacheVersion) : null;
            Set<Long> checkedSeen = null;
            com.recsys.recengine.filter.SeenGeneration generation=null;
            var settings=props.getCache();
            // 近期点击只影响普通推荐，不能把旧接口的数字用户反馈带入本人交付。
            boolean checkRecent = legacyExposure && props.getFilter().isSeenEnabled() && seenItemsFilter.recentClicksEnabled();
            var recent = checkRecent ? seenItemsFilter.recentClicks(req.userId()) : java.util.Optional.of(Set.<Long>of());
            if (recent.isEmpty()) {
                unknownFeedback();
                scope = null;
            }
            Set<Long> clicks = recent.orElseGet(Set::of);
            if(scope!=null && settings.isFeedbackGenerations()) {
                generation=seenItemsFilter.generation(req.userId()).orElse(null);
                if(generation==null || snapshotNamespace==null) {
                    unknownFeedback();
                    scope=null;
                } else {
                    // 本人偏好通道始终旁路结果缓存。旧兼容通道没有偏好许可，明确分域。
                    scope=scope.freeze(snapshotNamespace+"/legacy/no-preferences/"+generation.keyPart(),Set.of());
                }
            } else if (scope != null && snapshotNamespace != null) {
                var snapshot = props.getFilter().isSeenEnabled()
                        ? seenItemsFilter.snapshot(req.userId()) : java.util.Optional.<Set<Long>>empty();
                if (snapshot.isPresent() && snapshot.get().size() <= 10000 && snapshot.get().stream().allMatch(id -> id != null && id > 0)) {
                    checkedSeen = snapshot.get();
                    scope = scope.freeze(snapshotNamespace, checkedSeen);
                } else {
                    scope = null;
                }
            }
            // 同一投影代内的新点击必须隔离缓存及并发回源，旧请求迟写只能回填旧键。
            if (scope != null && !clicks.isEmpty()) {
                scope = scope.freeze("recent-click/v2/" + scope.feedback(), clicks);
            }
            if (scope == null) {
                cacheEvent("bypass");
            } else {
                RecCache.CacheEntry cached = recCache.get(scope);
                // 可以合并的只有普通候选。等待结果仍按当前主体核对，不能借走首个请求的交付。
                if(cached==null && generation!=null && legacyExposure) {
                    ticket=flights.enter(scope);
                    if(!ticket.leader()) {
                        cached=ticket.await(settings.getCoalesceWaitMs());
                        // 同代内首请求已经执行已看过滤与全看兜底。等待期间换代时必须拒绝原结果。
                        if(!generation.equals(seenItemsFilter.generation(req.userId()).orElse(null))) {
                            cacheEvent("join_changed");
                            throw com.recsys.platform.web.PersonalRequests.unavailable();
                        }
                        cacheEvent("joined");
                    } else {
                        // 首次未命中到取得槽位之间，上一位计算者可能刚刚回填完成。
                        cached=recCache.get(scope);
                    }
                }
                if(cached!=null && (ticket==null || ticket.leader()) && props.getFilter().isSeenEnabled()) {
                    boolean changed;
                    if(settings.isCandidateChecks()) {
                        var ids=cached.items().stream().map(RecommendItem::itemId).toList();
                        var overlap=seenItemsFilter.intersects(req.userId(),ids);
                        if(overlap.isEmpty()) { unknownFeedback();scope=null; }
                        changed=overlap.orElse(true);
                    } else {
                        if(checkedSeen==null) checkedSeen=seenItemsFilter.seenItems(req.userId());
                        changed=containsSeen(cached.items(),checkedSeen);
                    }
                    // 命中后也要复核反馈代。等待者已在 await 返回时复核。
                    if (!confirmGeneration(req.userId(),generation)) {
                        scope=null;
                        changed=true;
                    }
                    if(changed) {
                        cacheEvent("seen_changed");
                        checkedSeen=null;
                        cached=null;
                    }
                }
                if (cached != null && checkRecent && !confirmRecent(req.userId(), clicks)) {
                    scope = null;
                    cached = null;
                }
                if (cached != null) {
                    List<RecommendItem> delivered = deliveryItems(cached.items(), issue,deliveryScope);
                    RecommendResponse response = new RecommendResponse(
                            req.userId(), req.scene(), delivered, traceId, null);
                    if (issue) exposureLogger.log(req.userId(), req.scene(), cached.bucketTag(), delivered);
                    if(ticket!=null && ticket.leader()) ticket.complete(cached);
                    meterRegistry.counter("recsys.recommend.cache", "result", "hit").increment();
                    outcome = "cache";
                    return new NaturalCandidates(response, cached.bucketTag());
                }
                meterRegistry.counter("recsys.recommend.cache", "result", "miss").increment();
            }

            // 2. 冷启动判定 + 分层实验分桶
            // 每个普通请求只取一次快照，个人授权、沙箱与预演路径不混入普通行为。
            var profile = live ? recentVectors.resolve(req.userId()) : null;
            boolean cold = profile == null && coldStartDetector.isCold(req.userId());
            ExperimentDecision decision = frozen.assign(req.userId(), req.scene());
            String assigned = decision.bucketTag();
            // 策略对比台:强制覆盖本次的 rank/rerank/召回路,绕过分桶(applyTo 保留各层其它参数)。
            if (override != null) {
                override.applyTo(decision);
            }
            // 搜索(query 驱动)场景:query 即明确意图,冷用户也不该被冷启动覆盖冲淡 —— 走 query 主导链路。
            boolean queryDriven = req.hasQuery();
            // 显式策略覆盖时也跳过冷启动覆盖:否则冷用户会被强制多样性 rerank / COLD 召回路盖掉待对比的策略,失去可比性。
            boolean coldOverride = cold && !(queryDriven && props.getSearch().isBypassColdStart()) && override == null;
            coldTag = coldOverride;
            // 实验未指定排序策略时,编排回落全局配置,这里以 default 标记(实际策略由 RankRouter 决定)
            rankTag = decision.rankStrategy() != null ? decision.rankStrategy() : "default";

            // 冷启动覆盖 recall 层(探索路)与 bucket 标签;否则用实验的 recall 分桶
            List<RecallChannel> channels = coldOverride
                    ? List.of(RecallChannel.COLD, RecallChannel.HOT, RecallChannel.TAG)
                    : decision.recallChannels();
            String bucketTag = coldOverride
                    ? (decision.bucketTag().isEmpty() ? "cold" : "cold;" + decision.bucketTag())
                    : decision.bucketTag();

            boolean localSemantic = preview && semantic != null && semantic.supportsPreview();
            if (preview && !localSemantic && !channels.isEmpty() && channels.stream().allMatch(RecallChannel.SEMANTIC::equals))
                throw new com.recsys.platform.web.PublicHttpException(com.recsys.common.error.ErrorCode.SERVICE_UNAVAILABLE);

            // 2b. Query 理解:有 query 则解析,把归一化串喂 SEMANTIC、意图类目喂 TAG,
            // 并确保这两路在本次启用(即便实验把召回路限定成了别的子集)。
            Map<String, String> recallParams = Map.of();
            List<TermWeight> queryTerms = List.of();
            if (req.hasQuery()) {
                StructuredQuery sq = preview ? queryService.preview(req.query()) : queryService.parse(req.query(), req.userId());
                recallParams = buildRecallParams(sq);
                queryTerms = sq.terms();
                channels = withQueryChannels(channels);
                if(personal==null) log.debug("query 驱动召回 user={} q=[{}] intents={} channels={}",
                        req.userId(), sq.normalized(), sq.intents(), channels);
            }

            if (preview) {
                // 空列表在召回层表示全开。显式剔除外部语义路，实际执行时还须按本次客户端复核。
                if (!localSemantic) {
                    if (channels.isEmpty()) channels = List.of(RecallChannel.values());
                    channels = channels.stream().filter(channel -> channel != RecallChannel.SEMANTIC).toList();
                }
                recallParams = new HashMap<>(recallParams);
                recallParams.put(SemanticRecaller.LOCAL_ONLY, "true");
            }

            // 3. 召回(按本次启用的路)。explain 时挂 sink 收去重前每路原始召回数(null 则召回热路径零改动)。
            List<RecallItem> recalled = recallService.recall(new RecallContext(
                    req.userId(), Math.max(req.size() * 20, 200), req.scene(), channels, recallParams,
                    queryTerms, recallExplain, null, null, profile));
            if (measured) servingWindow.recall(recallExplain,recalled);
            if(personal!=null && !recalled.isEmpty()) {
                Set<Long> permitted=personal.eligible(recalled.stream().map(RecallItem::itemId).toList());
                recalled=recalled.stream().filter(r->permitted.contains(r.itemId())).toList();
            }
            if (recalled.isEmpty()) {
                meterRegistry.counter("recsys.recommend.empty", "stage", "recall").increment();
                outcome = "empty";
                if(confirmGeneration(req.userId(),generation) && ticket!=null && scope!=null)
                    ticket.complete(new RecCache.CacheEntry(List.of(),bucketTag));
                return new NaturalCandidates(new RecommendResponse(req.userId(), req.scene(), List.of(), traceId), bucketTag,cacheVersion,null);
            }

            // 已看过滤:剔除用户已正反馈过的物品。冷启动用户行为本就 < 阈值,过滤是空操作。
            var objectives=personal!=null && !queryDriven && "feed".equals(req.scene())?personal.objectives():null;
            boolean feedbackKnown=props.getFilter().isSeenEnabled();
            if(checkedSeen==null && (settings.isCandidateChecks() || objectives!=null) && props.getFilter().isSeenEnabled()) {
                var current=seenItemsFilter.snapshot(req.userId());
                feedbackKnown=current.isPresent();
                if(current.isEmpty()) { unknownFeedback();scope=null; }
                checkedSeen=current.orElseGet(Set::of);
            }
            Set<Long> seen = checkedSeen != null ? checkedSeen : (props.getFilter().isSeenEnabled()
                    ? seenItemsFilter.seenItems(req.userId()) : Set.of());

            Map<Long, Double> recallScore = new HashMap<>();
            Map<Long, List<String>> recallChannel = new LinkedHashMap<>();
            for (RecallItem r : recalled) {
                if (seen.contains(r.itemId()) || clicks.contains(r.itemId())) {
                    continue;
                }
                recallScore.merge(r.itemId(), r.recallScore(), Math::max);
                mergeChannels(recallChannel, r);
            }
            // 普通推荐全已看时先放宽历史过滤。能用其余物品凑满一页时仍排除刚点击的物品。
            // 以去重后的物品数判断，避免把多路命中算作多件；候选不足时保留原有兜底。
            if (recallScore.isEmpty()) {
                meterRegistry.counter("recsys.recommend.seen_cleared").increment();
                boolean skipRecent = !clicks.isEmpty() && recalled.stream().map(RecallItem::itemId)
                        .filter(id -> !clicks.contains(id)).distinct().limit(req.size()).count() == req.size();
                if (skipRecent) cacheEvent("recent_click_preserved");
                for (RecallItem r : recalled) {
                    if (skipRecent && clicks.contains(r.itemId())) continue;
                    recallScore.merge(r.itemId(), r.recallScore(), Math::max);
                    mergeChannels(recallChannel, r);
                }
            }
            List<Long> candidateIds = new ArrayList<>(recallScore.keySet());

            // 3b. 粗排:候选多时用轻量打分砍到 top-K,再进精排(补齐 召回→粗排→精排 漏斗;候选少则原样放行)。
            int preRankIn = candidateIds.size();
            candidateIds = preRankService.preRank(req.userId(), candidateIds, recallScore, req.scene());
            if (candidateIds.size() < preRankIn) {
                meterRegistry.counter("recsys.prerank", "result", "applied").increment();
            }

            // 4. 排序(按实验选中的策略;null 回落全局配置)
            RankRouter.Decision scoring = null;
            List<RankedItem> ranked;
            if (preview) {
                ranked = rankRouter.preview(req.userId(), candidateIds, req.scene(), decision.rankStrategy()).items();
            } else if (capture || measured || personal != null || explain && operations) {
                scoring = rankRouter.rankWithEvidence(req.userId(), candidateIds, req.scene(), decision.rankStrategy());
                ranked = scoring.items();
            } else {
                ranked = rankRouter.rank(req.userId(), candidateIds, req.scene(), decision.rankStrategy());
            }
            if (measured) servingWindow.rank(scoring);
            // 4b. 影子流量(P5):按比例异步用影子策略再排一次,只对比打点、不影响返回(零风险灰度评估)
            if(!preview && personal==null) shadowRankRunner.maybeShadow(req.userId(), candidateIds, req.scene(),
                    decision.rankStrategy(), ranked);

            // 5. 融合召回分 + 排序分(归一化召回分,权重可由 rank 层实验覆盖)。
            // 召回分已在 MultiChannelRecallService 内按路归一化到 [0,1],这里再做一次全局归一化兜底。
            double maxRecall = recallScore.values().stream().mapToDouble(Double::doubleValue).max().orElse(1.0);
            final double maxR = maxRecall <= 0 ? 1.0 : maxRecall;
            // 搜索场景用 search.* 一组权重/boost(query 相关性主导),否则用默认 fusion.*。
            // 实验参数仍可覆盖权重(doubleParam 的默认值按场景取)。
            RecEngineProperties.Search search = props.getSearch();
            double defRecallW = queryDriven ? search.getRecallWeight() : props.getFusion().getRecallWeight();
            double defRankW = queryDriven ? search.getRankWeight() : props.getFusion().getRankWeight();
            double recallWeight = decision.doubleParam(ExperimentDecision.LAYER_RANK, "recallWeight", defRecallW);
            double rankWeight = decision.doubleParam(ExperimentDecision.LAYER_RANK, "rankWeight", defRankW);
            Map<String, Double> boostMap = queryDriven
                    ? search.getChannelBoost() : props.getFusion().getChannelBoost();
            // 搜索温和个性化:用 BGE user_embedding 对候选算余弦亲和度,作乘性加成微调次序
            // (相关性仍主导;冷用户无向量则空表 = 无个性化)。权重 0 关闭。仅 query 驱动场景生效。
            double persW = search.getPersonalizationWeight();
            Map<Long, Double> affinity = Map.of();
            if (queryDriven && persW > 0) {
                affinity = profile == null ? personalizationScorer.affinity(req.userId(), candidateIds)
                        : recentVectors.affinity(req.userId(), profile, candidateIds);
            }
            // 召回路融合加权:按物品命中的召回路取最大 boost,乘到融合分上。
            // 默认让 TAG(含实时类目偏好 rt:user)不被 HOT/CF 热度压过;搜索场景则抬升 SEMANTIC/意图 TAG。
            // 流行度去偏:再乘 1/(1+item_pop_norm)^beta,系统性压低高热度、相对抬升长尾/语义(替代 channel-boost 打补丁)。
            // S5 热更新:融合旋钮读 Redis 覆盖层(recsys:tuning),缺则回退静态 yml —— 改权重免重启。
            RecEngineProperties.Fusion.PopDebias popCfg = props.getFusion().getPopDebias();
            double popBeta = tuning.getDouble("fusion.pop-debias.beta", popCfg.getBeta());
            boolean popDebias = tuning.getBoolean("fusion.pop-debias.enabled", popCfg.isEnabled()) && popBeta > 0;
            // 精排分数校准:把 rank 原始分映射成可比概率再进融合(isotonic 单调,不改单策略内排序,
            // 但让 recallWeight·rNorm + rankWeight·score 两项量纲一致;无表则原样返回,安全)。
            RecEngineProperties.Fusion.Calibration calibCfg = props.getFusion().getCalibration();
            boolean calibrate = tuning.getBoolean("fusion.calibration.enabled", calibCfg.isEnabled());
            // 近线增量学习 FTRL 信号:模型就绪时,融合分再加 ftrlWeight·pFtrl(user,item)(协同过滤味的近线学习分)。
            RecEngineProperties.Fusion.Ftrl ftrlCfg = props.getFusion().getFtrl();
            double ftrlWeight = tuning.getDouble("fusion.ftrl.weight", ftrlCfg.getWeight());
            boolean useFtrl = tuning.getBoolean("fusion.ftrl.enabled", ftrlCfg.isEnabled())
                    && ftrlWeight != 0 && ftrlScorer.isReady();
            // R7 全量 contextual bandit(LinUCB/Thompson):融合分再加 banditWeight·探索加成(用排序特征空间
            // 不确定性驱动欠曝上下文探索;模型缺失打分 0,默认关)。Thompson 每请求采一次 θ̃(整批候选共用)。
            RecEngineProperties.Fusion.Bandit banditCfg = props.getFusion().getBandit();
            double banditWeight = tuning.getDouble("fusion.bandit.weight", banditCfg.getWeight());
            double banditAlpha = tuning.getDouble("fusion.bandit.alpha", banditCfg.getAlpha());
            boolean useBandit = tuning.getBoolean("fusion.bandit.enabled", banditCfg.isEnabled())
                    && banditWeight != 0 && banditScorer.isReady();
            BanditScorer.Session banditSession = useBandit
                    ? banditScorer.forRequest(banditCfg.getMode(), banditAlpha) : null;
            List<RerankCandidate> fused = new ArrayList<>(ranked.size());
            for (RankedItem ri : ranked) {
                double rNorm = recallScore.getOrDefault(ri.itemId(), 0.0) / maxR;
                double rankScore = calibrate
                        ? recScoreCalibrator.calibrate(ri.score(), calibCfg.getModel()) : ri.score();
                // ftrl/bandit 抽成局部量(等价重构:未启用即 0),便于 explain 分项暴露、且不改数学。
                double ftrlTerm = useFtrl ? ftrlWeight * ftrlScorer.score(req.userId(), ri.itemId()) : 0.0;
                double banditTerm = useBandit ? banditWeight * banditSession.score(ri.featureSnapshot()) : 0.0;
                double base = recallWeight * rNorm + rankWeight * rankScore + ftrlTerm + banditTerm;
                double boost = RecEngineProperties.Fusion.boostFor(recallChannel.get(ri.itemId()), boostMap);
                double persBoost = 1.0 + persW * Math.max(0.0, affinity.getOrDefault(ri.itemId(), 0.0));
                double debias = 1.0;
                if (popDebias) {
                    double popNorm = ri.featureSnapshot() == null ? 0.0
                            : ri.featureSnapshot().getOrDefault("item_pop_norm", 0.0);
                    debias = 1.0 / Math.pow(1.0 + Math.max(0.0, popNorm), popBeta);
                }
                double finalScore = base * boost * persBoost * debias;
                if (explain) {
                    explainScores.put(ri.itemId(), new RecommendExplain.ScoreBreakdown(
                            rNorm, rankScore, ftrlTerm, banditTerm, base, boost, persBoost, debias, finalScore));
                }
                fused.add(new RerankCandidate(ri.itemId(), finalScore));
            }
            fused.sort((a, b) -> Double.compare(b.score(), a.score()));

            // 6. 重排(冷启动强制强多样性;否则按实验选中的策略)
            Map<String, String> rerankParams = new HashMap<>(decision.rerankParams());
            String rerankStrategy;
            if (coldOverride) {
                rerankStrategy = "diversity";
                rerankParams.put("maxSameCategory",
                        String.valueOf(props.getColdStart().getRerankMaxSameCategory()));
            } else {
                rerankStrategy = decision.rerankStrategy();
            }
            List<Long> fusedIds = fused.stream().map(RerankCandidate::itemId).toList();
            Map<Long, Item> itemMap = personal==null?contentGateway.findByIds(fusedIds):contentGateway.requiredItems(fusedIds);
            // 新策略在完整基线计算后逐批替换，任何一个头失效都保留原列表、实验参数和分数。
            var objective=objectives==null?null:objectives.evaluate(ranked,itemMap,feedbackKnown?seen:null);
            if(objective!=null && objective.applied()) {
                fused=fused.stream().map(c->new RerankCandidate(c.itemId(),objective.scores().get(c.itemId()).total())).toList();
            }
            if(personal!=null) fused=personal.apply(fused,itemMap);
            if(objective!=null && objective.applied()) fused=objectives.cap(fused,itemMap);
            // 先限制交付集合，避免解释、曝光和实际返回条数不一致。
            List<RecommendItem> rankedItems = rerankRouter.rerank(
                    rerankStrategy, fused, new RerankInput(req.size(), recallChannel, itemMap, rerankParams));
            if (rankedItems == null) rankedItems = List.of();
            boolean full = rankedItems.size() == req.size();
            if (!full) cacheEvent(rankedItems.size() > req.size() ? "overflow" : "short");
            // 排序与回源期间可能出现新反馈。先核对，才可签发曝光、唤醒等待者或填充原键。
            if (!confirmGeneration(req.userId(),generation)) scope=null;
            if (checkRecent && recent.isPresent() && !confirmRecent(req.userId(), clicks)) scope=null;
            List<RecommendItem> items = deliveryItems(
                    rankedItems.subList(0, Math.min(req.size(), rankedItems.size())), issue,deliveryScope);

            // explain:用上面本已算出的真实局部量组装逐阶段计数 / 去重前每路原始召回 / 去重后每路贡献 / 打分分解。
            RecommendExplain explainObj = explain
                    ? buildExplain(explainStages, recallExplain, recallChannel, explainScores,
                            recalled.size(), recallScore.size(), preRankIn, candidateIds.size(),
                            ranked.size(), fused.size(), items.size())
                    : null;
            if (operations && explainObj!=null && scoring!=null) {
                var execution = new RecommendExplain.Execution(cacheVersion,assigned,bucketTag,scoring.requested(),
                        scoring.served(),scoring.reason(),scoring.artifact(),rerankStrategy,
                        queryTerms.stream().map(TermWeight::term).toList());
                explainObj = new RecommendExplain(explainObj.stages(),explainObj.channelRecall(),
                        explainObj.channelContribution(),explainObj.scores(),execution);
            }
            RecommendResponse resp = new RecommendResponse(req.userId(), req.scene(), items, traceId, explainObj);

            // 只有普通交付才写入曝光与结果缓存，可靠交付开关也不能改变试跑语义。
            if (capture) {
                exposureLogger.logWithEvidence(req.userId(), req.scene(), bucketTag, items, cacheVersion, scoring);
            } else if (issue) {
                exposureLogger.log(req.userId(), req.scene(), bucketTag, items);
            }
            if (issue && scope != null && full) {
                if(generation==null) recCache.put(scope,items,bucketTag);
                else recCache.put(scope,items,bucketTag,generation.changedMs());
            }
            if(scope!=null && ticket!=null && ticket.leader()) ticket.complete(new RecCache.CacheEntry(
                    items.stream().map(i->i.withExposureId(null)).toList(),bucketTag));
            log.debug("推荐完成 user={} cold={} bucket=[{}] trace={} items={}",
                    req.userId(), cold, bucketTag, traceId, items.size());
            return new NaturalCandidates(resp,bucketTag,cacheVersion,personal==null?null:scoring,objective);
        } catch (Exception e) {
            outcome = "error";
            // 兼容新模式已承诺先提交，不能把交付失败包装为成功空集。
            if (legacyExposure && e instanceof com.recsys.platform.web.PublicHttpException failure) throw failure;
            if(personal==null) log.error("推荐失败 user={} trace={}: {}", req.userId(), traceId, e.getMessage(), e);
            else log.warn("本人候选计算失败 trace={} type={}",traceId,e.getClass().getSimpleName());
            // 新持久化交付不能把依赖未知固化成成功空结果；旧 API 兼容期保留原降级。
            if (!legacyExposure) throw new IllegalStateException("自然候选计算失败", e);
            return new NaturalCandidates(new RecommendResponse(req.userId(), req.scene(), List.of(), traceId), "");
        } finally {
            if(ticket!=null) ticket.close();
            sample.stop(Timer.builder("recsys.recommend.duration")
                    .description("推荐编排端到端耗时")
                    .tag("rank", rankTag)
                    .tag("cold", String.valueOf(coldTag))
                    .tag("outcome", outcome)
                    .publishPercentileHistogram()
                    .register(meterRegistry));
            org.slf4j.MDC.remove("userId");
            org.slf4j.MDC.remove("scene");
        }
    }

    /** 最终列表命中任一已看项就重算整页，避免直接删行丢失必要补位。 */
    static boolean containsSeen(List<RecommendItem> items, Set<Long> seen) {
        return !seen.isEmpty() && items.stream().anyMatch(item -> seen.contains(item.itemId()));
    }

    /** 回源、缓存命中和合并等待期间出现新点击时，禁止继续签发旧页。 */
    private boolean confirmRecent(long userId, Set<Long> expected) {
        var now = seenItemsFilter.recentClicks(userId);
        if (now.isEmpty()) {
            unknownFeedback();
            return false;
        }
        if (!expected.containsAll(now.get())) {
            cacheEvent("recent_click_changed");
            throw com.recsys.platform.web.PersonalRequests.unavailable();
        }
        return true;
    }

    /** 反馈换代后首请求与等待者一样拒绝旧页。来源未知时兼容模式只允许无缓存计算。 */
    private boolean confirmGeneration(long userId,com.recsys.recengine.filter.SeenGeneration expected) {
        if(expected==null) return true;
        var current=seenItemsFilter.generation(userId);
        if(current.isEmpty()) {
            unknownFeedback();
            return false;
        }
        if(!expected.equals(current.get())) {
            cacheEvent("generation_changed");
            throw com.recsys.platform.web.PersonalRequests.unavailable();
        }
        return true;
    }

    private void unknownFeedback() {
        cacheEvent("feedback_unknown");
        if(props.getCache().isStrictFreshness()) throw com.recsys.platform.web.PersonalRequests.unavailable();
    }

    private void cacheEvent(String reason) {
        meterRegistry.counter("recsys.recommend.result.cache.events", "reason", reason).increment();
    }

    /** 旧路径每次交付重新生成 ID；新候选清除缓存 ID，资格由持久化交付另行签发。 */
    private List<RecommendItem> deliveryItems(List<RecommendItem> items, boolean legacyExposure,String scope) {
        if (items == null || items.isEmpty()) {
            return List.of();
        }
        // 缓存命中和实时搜索在签发曝光前都核对内容权威。依赖不可用不得沿用旧许可。
        if(guardCatalog){
            var live=new java.util.HashSet<>(catalog.allowed(items.stream().map(RecommendItem::itemId).toList()));
            items=items.stream().filter(i->live.contains(i.itemId())).toList();
        }
        return items.stream()
                .map(item -> item.withExposureId(!legacyExposure?null:scope==null?UUID.randomUUID().toString()
                        :com.recsys.common.behavior.LegacyDelivery.exposure(scope)))
                .toList();
    }

    /**
     * 组装 explain:逐阶段候选 in/out、去重前每路原始召回数(来自召回 sink)、去重后每路对候选池的贡献数、
     * 打分分解。全部用编排主流程本已算出的真实局部量,无任何虚构。
     */
    private static RecommendExplain buildExplain(
            List<RecommendExplain.Stage> stages,
            RecallExplain recallExplain,
            Map<Long, List<String>> recallChannel,
            Map<Long, RecommendExplain.ScoreBreakdown> scores,
            int recalledSize, int filteredSize, int preRankIn, int preRankOut,
            int rankedSize, int fusedSize, int finalSize) {
        stages.add(new RecommendExplain.Stage("recall", recalledSize, recalledSize));
        stages.add(new RecommendExplain.Stage("filter", recalledSize, filteredSize));
        stages.add(new RecommendExplain.Stage("preRank", preRankIn, preRankOut));
        stages.add(new RecommendExplain.Stage("rank", preRankOut, rankedSize));
        stages.add(new RecommendExplain.Stage("fusion", rankedSize, fusedSize));
        stages.add(new RecommendExplain.Stage("rerank", fusedSize, finalSize));

        // 去重前每路原始召回数(sink 真值)
        List<RecommendExplain.ChannelRecall> channelRecall = new ArrayList<>();
        if (recallExplain != null) {
            for (var e : recallExplain.perChannel().entrySet()) {
                channelRecall.add(new RecommendExplain.ChannelRecall(e.getKey().name(), e.getValue()));
            }
        }
        // 去重后每路对候选池的贡献数(同一 item 命中多路则各路各计一次)
        Map<String, Integer> contrib = new LinkedHashMap<>();
        for (List<String> chs : recallChannel.values()) {
            for (String ch : chs) {
                contrib.merge(ch, 1, Integer::sum);
            }
        }
        List<RecommendExplain.ChannelContribution> channelContribution = new ArrayList<>();
        for (var e : contrib.entrySet()) {
            channelContribution.add(new RecommendExplain.ChannelContribution(e.getKey(), e.getValue()));
        }
        return new RecommendExplain(stages, channelRecall, channelContribution, scores);
    }

    /** 召回路里属于 query 驱动的两路:SEMANTIC 用归一化 query,TAG 叠加意图类目。 */
    private static final List<RecallChannel> QUERY_CHANNELS =
            List.of(RecallChannel.SEMANTIC, RecallChannel.LEXICAL, RecallChannel.TAG);

    /**
     * 把结构化 query 转成召回参数:
     * {@code query} = 归一化串(SEMANTIC 读),{@code intentCategories} = "类目:分,..."(TAG 读)。
     */
    private static Map<String, String> buildRecallParams(StructuredQuery sq) {
        Map<String, String> params = new HashMap<>();
        // 搜索:词法(LEXICAL/BM25)+ 向量(SEMANTIC)等多路按 RRF 融合(混合检索)
        params.put("recall-fusion", "rrf");
        if (sq.normalized() != null && !sq.normalized().isBlank()) {
            params.put("query", sq.normalized());
        }
        if (!sq.intents().isEmpty()) {
            params.put("intentCategories", sq.intents().stream()
                    .map(cs -> cs.category() + ":" + cs.score())
                    .collect(Collectors.joining(",")));
        }
        return params;
    }

    /**
     * 确保 query 驱动的召回路在本次启用。channels 为空(全开)时无需改动;
     * 非空(实验限定了子集)时把 SEMANTIC/TAG 并入,使 query 信号不被实验子集挡掉。
     */
    private static List<RecallChannel> withQueryChannels(List<RecallChannel> channels) {
        if (channels.isEmpty()) {
            return channels; // 全开,SEMANTIC/TAG 本就在内
        }
        LinkedHashSet<RecallChannel> set = new LinkedHashSet<>(channels);
        set.addAll(QUERY_CHANNELS);
        return new ArrayList<>(set);
    }

    /**
     * 合并一条召回结果的来源到 itemId -> 召回路名列表(主路在首位,去重)。
     * 多路命中同一物品时,各路的 channels 全集都并入,recallFrom 因此能反映"几路同时命中"。
     */
    private static void mergeChannels(Map<Long, List<String>> recallChannel, RecallItem r) {
        List<String> names = recallChannel.computeIfAbsent(r.itemId(), k -> new ArrayList<>());
        for (RecallChannel ch : r.channels()) {
            String name = ch.name();
            if (!names.contains(name)) {
                names.add(name);
            }
        }
    }
}
