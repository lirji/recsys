package com.recsys.recengine;

import com.recsys.common.ad.BlendedFeedResponse;
import com.recsys.common.ad.SearchAdsResponse;
import com.recsys.common.dto.RecommendRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import java.time.Instant;

/**
 * 搜索广告入口(docs/05 §5):
 * <ul>
 *   <li>{@code GET /api/search-ads?q=&userId=&slots=&scene=} —— query 驱动,返回按 eCPM 竞价、
 *       GSP 计费后的赞助广告;与自然推荐 {@code /api/recommend} 并存。</li>
 *   <li>{@code POST /api/ad/click} —— 点击回传,CPC 扣预算 + 落 CLICK。</li>
 *   <li>{@code POST /api/ad/conversion} —— 转化回传(advertiser),落 CONVERSION。</li>
 *   <li>{@code GET /api/feed?q=&userId=&size=&scene=} —— <b>混排信息流</b>:自然推荐 + 赞助广告
 *       按 Ad Load 规则(位次/密度 + 频控)混排(docs/05 §4.8)。</li>
 * </ul>
 * 点击/转化都需带搜索/信息流响应里的 {@code requestId} 做计费归因。
 */
@RestController
public class SearchAdsController {

    private final SearchAdsOrchestrator orchestrator;
    private final FeedOrchestrator feedOrchestrator;

    public SearchAdsController(SearchAdsOrchestrator orchestrator, FeedOrchestrator feedOrchestrator) {
        this.orchestrator = orchestrator;
        this.feedOrchestrator = feedOrchestrator;
    }

    @org.springframework.security.access.prepost.PreAuthorize("hasRole('ADMIN') and @resourceAccess.userAction(#userId,'auction')")
    @GetMapping("/api/search-ads")
    public SearchAdsResponse searchAds(
            @RequestParam("q") String q,
            @RequestParam(required = false, defaultValue = "0") long userId,
            @RequestParam(required = false, defaultValue = "0") int slots,
            @RequestParam(required = false, defaultValue = RecommendRequest.DEFAULT_SCENE) String scene) {
        return orchestrator.searchAds(userId, q, slots, scene);
    }

    /** 混排信息流:自然结果 + 广告按 Ad Load 混排(广告带"赞助"标记)。 */
    @org.springframework.security.access.prepost.PreAuthorize("hasRole('ADMIN') and @resourceAccess.userAction(#userId,'deliver')")
    @GetMapping("/api/feed")
    public BlendedFeedResponse feed(
            @RequestParam(required = false) String q,
            @RequestParam(required = false, defaultValue = "0") long userId,
            @RequestParam(required = false, defaultValue = "0") int size,
            @RequestParam(required = false) String scene) {
        return feedOrchestrator.feed(userId, q, size, scene);
    }

    @PostMapping("/api/ad/click")
    public void click(
            @RequestParam("requestId") String requestId,
            @RequestParam("adId") long adId,
            @RequestParam(required = false, defaultValue = "0") long userId) {
        orchestrator.recordClick(requestId, adId, userId);
    }

    @PostMapping("/api/ad/conversion")
    public void conversion(
            @RequestParam("requestId") String requestId,
            @RequestParam("adId") long adId,
            @RequestParam(required = false, defaultValue = "0") long userId) {
        orchestrator.recordConversion(requestId, adId, userId);
    }

    /** A7 广告主独立转化事实；eventId 重试幂等，不依赖 requestId/adId。 */
    @PostMapping("/api/ad/outcome")
    public boolean outcome(
            @RequestParam("eventId") String eventId,
            @RequestParam("advertiserId") long advertiserId,
            @RequestParam("userId") long userId,
            @RequestParam(required = false, defaultValue = "purchase") String objective,
            @RequestParam(required = false, defaultValue = "0") double value,
            @RequestParam(required = false) Long occurredAtEpochMs) {
        Instant occurredAt = occurredAtEpochMs == null ? Instant.now() : Instant.ofEpochMilli(occurredAtEpochMs);
        return orchestrator.recordOutcome(eventId, advertiserId, userId, objective, value, occurredAt);
    }
}
