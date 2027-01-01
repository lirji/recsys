package com.recsys.recengine;

import com.recsys.ad.AdProperties;
import com.recsys.common.ad.SearchAdsResponse;
import com.recsys.common.ad.SponsoredAd;
import com.recsys.common.query.QueryUnderstandingService;
import com.recsys.common.query.StructuredQuery;
import com.recsys.recengine.ad.AdServingGateway;
import com.recsys.recengine.experiment.ExperimentService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * 搜索广告编排(docs/05 §5)——微服务化后瘦身为「query 理解 + 实验分配 + 委托广告在线服务」。
 *
 * <p>rec-engine 保留 <b>query 理解</b>({@link QueryUnderstandingService},与推荐同一实现、单一来源)
 * 与 <b>广告分层 A/B 分配</b>({@link ExperimentService#adVariant},本地态、变体覆盖 reserve-price 等),
 * 之后把「已解析 query + adBucket + reserve」交给 {@link AdServingGateway}——
 * 默认进程内直调 {@code AdPipeline}(单体回退),{@code recsys.ad.serving.mode=grpc} 时跨进程调
 * {@code recsys-ad-serving}。广告召回/竞价/GSP/DCO/GD 的实现在 supplier 侧,rec-engine 不再感知。
 *
 * <p>旧 GET 只返回报价，FEED 与搜索在各自确认最终位置后再统计。
 */
@Service
@EnableConfigurationProperties(AdProperties.class)
public class SearchAdsOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(SearchAdsOrchestrator.class);

    private final QueryUnderstandingService queryService;
    private final ExperimentService experimentService;
    private final AdServingGateway gateway;
    private final AdProperties props;
    private final TraceIds traceIds;
    private final Counter fill;

    public SearchAdsOrchestrator(QueryUnderstandingService queryService,
                                 ExperimentService experimentService,
                                 AdServingGateway gateway,
                                 AdProperties props,
                                 TraceIds traceIds) {
        this(queryService, experimentService, gateway, props, traceIds, io.micrometer.core.instrument.Metrics.globalRegistry);
    }

    @Autowired
    public SearchAdsOrchestrator(QueryUnderstandingService queryService, ExperimentService experimentService,
                                 AdServingGateway gateway, AdProperties props, TraceIds traceIds, MeterRegistry meters) {
        this.fill = meters.counter("recsys.ad.fill");
        this.queryService = queryService;
        this.experimentService = experimentService;
        this.gateway = gateway;
        this.props = props;
        this.traceIds = traceIds;
    }

    /** 搜索直接按竞价顺序确认返回位，报价只用于观察。它不经过 FEED 版位或冻结流程。 */
    public SearchAdsResponse searchAds(long userId, String query, int slots, String scene) {
        var result = candidates(userId, query, slots, scene);
        int limit = Math.max(0, slots > 0 ? slots : props.getSlots());
        var selected = result.ads().stream().limit(limit).toList();
        observe("search", result.requestId(), selected.stream().map(SponsoredAd::position).toList());
        return new SearchAdsResponse(result.userId(), result.query(), result.requestId(), selected, result.traceId());
    }

    /** 仅统计最终返回位，不写有效曝光。请求号和位置只进调试日志，避免高基数标签。 */
    void observe(String placement, String requestId, List<Integer> positions) {
        fill.increment(positions.size());
        log.debug("广告最终位 placement={} req={} positions={}", placement, requestId, positions);
    }

    /** 纯候选，Feed 必须等自然结果与频控完成才能确认位置。 */
    SearchAdsResponse candidates(long userId, String query, int slots, String scene) {
        if (query == null || query.isBlank()) {
            return new SearchAdsResponse(userId, query, UUID.randomUUID().toString(), List.of(), traceIds.current());
        }

        // 1. Query 理解(复用与推荐同一实现;query 理解单一来源在 rec-engine)
        StructuredQuery sq = queryService.parse(query, userId);

        // 2. 广告分层 A/B 分配:adBucket(兼容旧请求)+ reserve(变体可覆盖)
        var adVariant = experimentService.adVariant(userId);
        String adBucket = adVariant != null ? adVariant.getName() : "default";
        double reserve = adVariant != null && adVariant.getParams().containsKey("reserve-price")
                ? parseDouble(adVariant.getParams().get("reserve-price"), props.getAuction().getReservePrice())
                : props.getAuction().getReservePrice();

        // 3. 委托广告在线服务(in-process AdPipeline 或 gRPC recsys-ad-serving)执行整条广告管线
        SearchAdsResponse resp = gateway.searchAds(userId, sq, slots, scene, adBucket, reserve);
        // supplier(AdPipeline / ad-serving)侧生成的 traceId 仅其内部使用;对外统一用本进程 OTel traceId
        // (in-process 同一 span、gRPC 时同一分布式 trace),与日志 %X{traceId} / Tempo 完全一致,便于前端钻取。
        SearchAdsResponse aligned = new SearchAdsResponse(
                resp.userId(), resp.query(), resp.requestId(), resp.ads(), traceIds.current());
        log.debug("搜索广告 user={} q=[{}] adBucket={} 竞得={} trace={}",
                userId, sq.normalized(), adBucket, aligned.ads().size(), aligned.traceId());
        return aligned;
    }

    /** 点击计费(委托 supplier;反作弊 + 归因校验在 supplier 侧)。 */
    public void recordClick(String requestId, long adId, long userId) {
        gateway.recordClick(requestId, adId, userId);
    }

    /** 转化回传(委托 supplier)。 */
    public void recordConversion(String requestId, long adId, long userId) {
        gateway.recordConversion(requestId, adId, userId);
    }

    public boolean recordOutcome(String eventId, long advertiserId, long userId,
                                 String objective, double value, Instant occurredAt) {
        return gateway.recordOutcome(eventId, advertiserId, userId, objective, value, occurredAt);
    }

    private static double parseDouble(String s, double def) {
        if (s == null) {
            return def;
        }
        try {
            return Double.parseDouble(s.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }
}
