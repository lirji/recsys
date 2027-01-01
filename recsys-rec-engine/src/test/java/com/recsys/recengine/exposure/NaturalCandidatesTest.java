package com.recsys.recengine.exposure;

import com.recsys.common.dto.*;
import com.recsys.common.query.QueryUnderstandingService;
import com.recsys.common.rank.RankedItem;
import com.recsys.common.recall.*;
import com.recsys.rank.*;
import com.recsys.recengine.*;
import com.recsys.recengine.content.ContentGateway;
import com.recsys.recengine.coldstart.ColdStartDetector;
import com.recsys.recengine.experiment.*;
import com.recsys.recengine.filter.SeenItemsFilter;
import com.recsys.recengine.rerank.RerankRouter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/** 对真实编排方法回归两条候选路径，防止自然签发再次触发响应即曝光。 */
@Tag("natural-exposure")
class NaturalCandidatesTest {
    RecCache cache=mock(RecCache.class);
    ExposureLogger exposures=mock(ExposureLogger.class);
    RecallService recall=mock(RecallService.class);
    RankRouter ranks=mock(RankRouter.class);
    PreRankService pre=mock(PreRankService.class);
    ExperimentService experiments=mock(ExperimentService.class);
    RerankRouter reranks=mock(RerankRouter.class);
    RecommendOrchestrator orchestrator;
    ColdStartDetector cold = mock(ColdStartDetector.class);
    SimpleMeterRegistry metrics = new SimpleMeterRegistry();
    final RecEngineProperties settings = new RecEngineProperties();
    ContentGateway content=mock(ContentGateway.class);
    SeenItemsFilter seen=mock(SeenItemsFilter.class);
    ShadowRankRunner shadow=mock(ShadowRankRunner.class);
    RecommendRequest request=new RecommendRequest(1,3,"feed");
    @BeforeEach void setup() {
        var trace=mock(TraceIds.class);when(trace.current()).thenReturn("trace");
        orchestrator=new RecommendOrchestrator(recall,ranks,pre,shadow,content,cache,settings,
                experiments,reranks,exposures,cold,seen,mock(QueryUnderstandingService.class),
                mock(PersonalizationScorer.class),mock(RecScoreCalibrator.class),mock(FtrlScorer.class),mock(BanditScorer.class),mock(DynamicTuningService.class),trace,metrics);
    }
    /** 真实推荐忽略旧页；下一次请求重读，独立沙箱仍可使用自己的候选缓存。 */
    @Test void liveVectorIsRequestScopedAndDoesNotEnterSandbox() {
        var live = mock(com.recsys.recall.RecentVectorSource.class);
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(orchestrator, "recentVectors", live);
        var values = new float[768];
        values[0] = 1;
        var vector = new RequestVector(1, "a".repeat(64), values);
        when(live.resolve(1)).thenReturn(vector).thenReturn(null);
        when(experiments.assign(1,"feed")).thenReturn(new ExperimentDecision());
        when(recall.recall(any())).thenReturn(List.of());
        orchestrator.recommend(request);
        orchestrator.recommend(request);
        verifyNoInteractions(cache);
        var captured = org.mockito.ArgumentCaptor.forClass(RecallContext.class);
        verify(recall, times(2)).recall(captured.capture());
        assertSame(vector, captured.getAllValues().get(0).requestVector());
        assertNull(captured.getAllValues().get(1).requestVector());
        orchestrator.naturalCandidates(request);
        verify(live, times(2)).resolve(1);
        verify(cache).get(any(RecCache.Scope.class));
    }

    @Test void personalHardRestrictionsPrecedeSeenFallbackAndStayOutOfLegacy() {
        var blocked=new com.recsys.common.personal.Preferences.Rule(UUID.randomUUID(),
                com.recsys.common.personal.Preferences.Kind.BLOCK_ITEM,"2",0,null,1);
        var prefs=new com.recsys.common.personal.Preferences.Snapshot(1,1,true,true,false,List.of(blocked));
        var personal=new com.recsys.recengine.personal.PersonalRanking(prefs,ids->Set.of(1L,2L));
        when(experiments.freeze("v1")).thenReturn(experiments);
        when(experiments.pinnedVersion()).thenReturn("v1");
        when(experiments.assign(1,"feed")).thenReturn(new ExperimentDecision());
        when(seen.seenItems(1)).thenReturn(Set.of(1L,2L,3L));
        when(recall.recall(any())).thenReturn(List.of(new RecallItem(1,1,RecallChannel.HOT),
                new RecallItem(2,1,RecallChannel.HOT),new RecallItem(3,1,RecallChannel.HOT)));
        when(pre.preRank(eq(1L),eq(List.of(1L)),anyMap(),eq("feed"))).thenReturn(List.of(1L));
        when(content.requiredItems(List.of(1L))).thenReturn(Map.of(1L,new com.recsys.content.Item(1,"A","Action",List.of(),"",1)));
        var decision=new RankRouter.Decision(List.of(new RankedItem(1,.5,Map.of())),"onnx","rule","not_ready","b1");
        when(ranks.rankWithEvidence(1,List.of(1L),"feed",null)).thenReturn(decision);
        when(reranks.rerank(anyString(),anyList(),any())).thenReturn(List.of(new RecommendItem(1,.5,List.of("HOT"),"reason")));
        var candidates=orchestrator.personalCandidates(request,"v1",personal);
        assertEquals("v1",candidates.version());
        assertEquals(decision,candidates.scoring());
        assertEquals(List.of(1L),candidates.response().items().stream().map(RecommendItem::itemId).toList());
        var none=new com.recsys.recengine.personal.PersonalRanking(prefs,ids->Set.of(2L));
        assertTrue(orchestrator.personalCandidates(request,"v1",none).response().items().isEmpty());
        verifyNoInteractions(cache,exposures,shadow);
    }

    /** 投影落后且其余候选全已看时，能补齐一页就不重新推荐刚点击的物品。 */
    @Test void fallbackPrefersOlderSeenItemsWithoutCountingDuplicateChannelsTwice() {
        when(seen.recentClicksEnabled()).thenReturn(true);
        when(seen.recentClicks(1)).thenReturn(Optional.of(Set.of(1L)));
        when(seen.seenItems(1)).thenReturn(Set.of(2L, 3L, 4L));
        when(experiments.assign(1,"feed")).thenReturn(new ExperimentDecision());
        var pool = List.of(new RecallItem(1,9,RecallChannel.HOT), new RecallItem(2,2,RecallChannel.HOT),
                new RecallItem(2,3,RecallChannel.TAG), new RecallItem(3,2,RecallChannel.HOT),
                new RecallItem(4,1,RecallChannel.HOT));
        when(recall.recall(any())).thenReturn(pool, pool.subList(0,4), pool.subList(0,1));
        var inputs = new ArrayList<Set<Long>>();
        when(pre.preRank(eq(1L),anyList(),anyMap(),eq("feed"))).thenAnswer(call -> {
            inputs.add(Set.copyOf(call.<List<Long>>getArgument(1)));
            return List.of();
        });
        for (int i=0; i<3; i++) orchestrator.recommend(request);
        assertEquals(List.of(Set.of(2L,3L,4L), Set.of(1L,2L,3L), Set.of(1L)), inputs);
    }

    /** 点击在缓存读取期间到达，旧页不得签发，更不能记作曝光。 */
    @Test void clickDuringCacheReadRejectsStaleDelivery() {
        when(seen.recentClicksEnabled()).thenReturn(true);
        when(seen.recentClicks(1)).thenReturn(Optional.of(Set.<Long>of())).thenReturn(Optional.of(Set.of(1L)));
        var items = List.of(new RecommendItem(1,.5,List.of("HOT"),"reason"));
        when(cache.get(new RecCache.Scope(1,"feed",3,null))).thenReturn(new RecCache.CacheEntry(items,"rank:original"));
        var failure = assertThrows(com.recsys.platform.web.PublicHttpException.class,
                () -> orchestrator.recommend(request));
        assertEquals(503, failure.getStatusCode().value());
        verifyNoInteractions(exposures, recall);
    }

    /** 开启严格模式后，提示读取故障不可解释为没有近期点击。 */
    @Test void unavailableRecentClicksRejectStrictRequestBeforeCacheRead() {
        settings.getCache().setStrictFreshness(true);
        when(seen.recentClicksEnabled()).thenReturn(true);
        when(seen.recentClicks(1)).thenReturn(Optional.empty());
        var failure = assertThrows(com.recsys.platform.web.PublicHttpException.class,
                () -> orchestrator.recommend(request));
        assertEquals(503, failure.getStatusCode().value());
        verifyNoInteractions(cache, exposures, recall);
    }

    @Test void cachedCandidatesDropOldExposureIdentityWithoutLegacySideEffects() {
        var response=new RecommendResponse(1,"feed",List.of(new RecommendItem(1,.5,List.of("HOT"),"reason","old")),"old-trace");
        when(cache.get(new RecCache.Scope(1,"feed",3,null))).thenReturn(new RecCache.CacheEntry(response.items(),"rank:original"));
        var candidates=orchestrator.naturalCandidates(request);
        assertNull(candidates.response().items().getFirst().exposureId());assertEquals("rank:original",candidates.bucket());
        verifyNoInteractions(exposures,recall);verify(cache,never()).put(any(),anyList(),anyString());
        var legacy=orchestrator.recommend(request);assertNotEquals("old",legacy.items().getFirst().exposureId());
        verify(exposures).log(eq(1L),eq("feed"),eq("rank:original"),eq(legacy.items()));
    }
    @Test void freshPipelineAlsoAvoidsLegacyExposureAndCacheWrite() {
        var decision=new ExperimentDecision();decision.put("rank","test",Map.of());when(experiments.assign(1,"feed")).thenReturn(decision);
        when(recall.recall(any())).thenReturn(List.of(new RecallItem(1,1,RecallChannel.HOT)));
        when(pre.preRank(anyLong(),anyList(),anyMap(),anyString())).thenReturn(List.of(1L));
        when(ranks.rank(anyLong(),anyList(),anyString(),isNull())).thenReturn(List.of(new RankedItem(1,.5,Map.of())));
        when(reranks.rerank(anyString(),anyList(),any())).thenReturn(List.of(new RecommendItem(1,.5,List.of("HOT"),"reason")));
        var result=orchestrator.naturalCandidates(request);assertEquals(1,result.response().items().size());assertEquals("rank:test",result.bucket());
        assertNull(result.response().items().getFirst().exposureId());verifyNoInteractions(exposures);verify(cache,never()).put(any(),anyList(),anyString());
        var legacy=orchestrator.recommend(request);assertNotNull(legacy.items().getFirst().exposureId());
        verify(exposures).log(eq(1L),eq("feed"),eq("rank:test"),eq(legacy.items()));verify(cache,never()).put(any(),anyList(),anyString());
    }
    @Test void isolatedPilotBypassesBothArmsAndRecordsActualDecision() {
        when(ranks.evidenceEnabled()).thenReturn(true);
        when(recall.recall(any())).thenReturn(List.of(new RecallItem(1,1,RecallChannel.HOT)));
        when(pre.preRank(anyLong(),anyList(),anyMap(),anyString())).thenReturn(List.of(1L));
        when(reranks.rerank(anyString(),anyList(),any())).thenReturn(List.of(
                new RecommendItem(1,.5,List.of("HOT"),"reason")));
        for (String arm : List.of("v1","onnx")) {
            var decision=new ExperimentDecision();
            decision.put("rank",arm,Map.of("strategy",arm));
            when(experiments.assign(1,"feed")).thenReturn(decision);
            var chosen=new RankRouter.Decision(List.of(new RankedItem(1,.5,Map.of())),arm,"rule",
                    arm.equals("onnx")?"not_ready":"ok","b1");
            when(ranks.rankWithEvidence(1,List.of(1L),"feed",arm)).thenReturn(chosen);
            var response=orchestrator.recommend(request);
            assertEquals(1,response.items().size());
            verify(exposures).logWithEvidence(1,"feed","rank:"+arm,response.items(),null,chosen);
        }
        verifyNoInteractions(cache);
    }

    /** 同一编排实例内核对排序入口、成功决策和交付。替身只验证编排，模型执行另由 RankEvidenceTest 取证。 */
    @Test void ordinaryWindowCountsFailuresAndExcludesDiagnosticsAndCache() {
        var window = mock(ServingWindow.class);
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(orchestrator, "observe", window);
        var ids = List.of(1L);
        var ranked = List.of(new RankedItem(1, .5, Map.of()));
        var items = List.of(new RecommendItem(1, .5, List.of("HOT"), "reason"));
        var hit = new RankRouter.Decision(ranked, "onnx", "onnx", "ok", "a".repeat(64));
        var fallback = new RankRouter.Decision(ranked, "onnx", "rule", "not_ready", "b3");
        when(experiments.assign(1, "feed")).thenAnswer(invocation -> {
            var assignment = new ExperimentDecision();
            assignment.put("rank", "onnx", Map.of("strategy", "onnx"));
            return assignment;
        });
        when(pre.preRank(anyLong(), anyList(), anyMap(), anyString())).thenReturn(ids);
        when(reranks.rerank(anyString(), anyList(), any())).thenReturn(items);
        when(cold.isCold(1)).thenReturn(false, true, false);
        var pool = List.of(new RecallItem(1, 1, RecallChannel.HOT));
        when(recall.recall(any())).thenReturn(pool).thenReturn(pool).thenReturn(List.of()).thenReturn(pool);
        when(ranks.rankWithEvidence(1, ids, "feed", "onnx")).thenReturn(hit).thenReturn(fallback)
                .thenThrow(new IllegalStateException("rank failed"));

        var warm = orchestrator.recommend(request);
        var exploratory = orchestrator.recommend(request);
        verify(exposures).log(1, "feed", "cold;rank:onnx", exploratory.items());
        verify(recall).recall(argThat(ctx -> ctx.enabledChannels().contains(RecallChannel.COLD)));
        assertTrue(orchestrator.recommend(request).items().isEmpty()); // 召回为空
        assertTrue(orchestrator.recommend(request).items().isEmpty()); // 兼容旧接口，排序失败返回空页
        when(cache.get(any(RecCache.Scope.class))).thenReturn(new RecCache.CacheEntry(items, "rank:onnx"));
        var cached = orchestrator.recommend(request);
        assertEquals(3, warm.items().size() + exploratory.items().size() + cached.items().size());
        assertNotEquals(warm.items().getFirst().exposureId(), cached.items().getFirst().exposureId());
        assertEquals(5, metrics.get("recsys.recommend.duration").timers().stream()
                .mapToLong(io.micrometer.core.instrument.Timer::count).sum());
        for (String outcome : List.of("empty", "error", "cache")) {
            assertEquals(1, metrics.get("recsys.recommend.duration").tag("outcome", outcome).timer().count());
        }
        // 只有 2 次决策完成，实际采用率为 1/3。解释与覆盖仍执行排序，但不得混进普通样本。
        when(ranks.preview(1, ids, "feed", "onnx")).thenReturn(hit);
        when(ranks.preview(1, ids, "feed", "v1")).thenReturn(new RankRouter.Decision(ranked,"v1","rule","ok","b3"));
        assertEquals(1, orchestrator.recommend(request, true).items().size());
        assertEquals(1, orchestrator.recommend(request, false, StrategyOverride.of("v1", null, null)).items().size());
        verify(ranks).preview(1, ids, "feed", "onnx");
        verify(ranks).preview(1, ids, "feed", "v1");
        verify(ranks, times(3)).rankWithEvidence(1, ids, "feed", "onnx");
        verify(window).rank(hit);
        verify(window).rank(fallback);
        verify(window, times(2)).rank(any());
        verify(cache, times(5)).get(any(RecCache.Scope.class));
    }

    @Test void explainAndOverridesBypassBothDirections() {
        when(experiments.assign(1,"feed")).thenReturn(new ExperimentDecision());
        when(recall.recall(any())).thenReturn(List.of(new RecallItem(1,1,RecallChannel.HOT)));
        when(pre.preRank(anyLong(),anyList(),anyMap(),anyString())).thenReturn(List.of(1L));
        when(ranks.rank(anyLong(),anyList(),anyString(),nullable(String.class))).thenReturn(List.of(new RankedItem(1,.5,Map.of())));
        when(ranks.preview(anyLong(),anyList(),anyString(),nullable(String.class)))
                .thenReturn(new RankRouter.Decision(List.of(new RankedItem(1,.5,Map.of())),"v1","rule","ok","b3"));
        var items=List.of(1L,2L,3L).stream().map(id -> new RecommendItem(id,.5,List.of("HOT"),"reason")).toList();
        when(reranks.rerank(anyString(),anyList(),any())).thenReturn(items);
        for (var override : List.of(new StrategyOverride("v1",null,null),new StrategyOverride(null,"diversity",null),
                new StrategyOverride(null,null,"HOT"))) {
            assertEquals(3, orchestrator.recommend(request,false,override).items().size());
        }
        var preview = orchestrator.recommend(request,true);
        assertEquals(3, preview.items().size());
        assertTrue(preview.items().stream().allMatch(item -> item.exposureId() == null));
        verifyNoInteractions(cache,exposures,shadow);

        var excess = new ArrayList<>(items);
        excess.add(new RecommendItem(4,.5,List.of("HOT"),"extra"));
        when(reranks.rerank(anyString(),anyList(),any())).thenReturn(excess);
        var limited = orchestrator.recommend(request);
        assertEquals(3,limited.items().size());
        verify(exposures).log(eq(1L),eq("feed"),anyString(),eq(limited.items()));
        verify(cache,never()).put(any(),anyList(),anyString());
    }

    @Test void durableCompatibilityUsesIndependentKeysAndReturnsNoSuccessIfCommitFails() {
        var store=mock(com.recsys.recengine.legacy.LegacyDeliveryStore.class);
        when(store.scope()).thenReturn("trial");
        orchestrator.deliverySource(store);
        when(experiments.assign(1,"feed")).thenReturn(new ExperimentDecision());
        when(recall.recall(any())).thenReturn(List.of(new RecallItem(1,1,RecallChannel.HOT)));
        when(pre.preRank(anyLong(),anyList(),anyMap(),anyString())).thenReturn(List.of(1L));
        var choice=new RankRouter.Decision(List.of(new RankedItem(1,.5,Map.of())),"onnx","rule","not_ready",null);
        when(ranks.rankWithEvidence(anyLong(),anyList(),anyString(),nullable(String.class))).thenReturn(choice);
        when(reranks.rerank(anyString(),anyList(),any())).thenReturn(List.of(new RecommendItem(1,.5,List.of("HOT"),"reason")));
        var first=orchestrator.recommend(request);
        var second=orchestrator.recommend(request);
        assertTrue(com.recsys.common.behavior.LegacyDelivery.matches("trial",first.items().getFirst().exposureId()));
        assertNotEquals(first.items().getFirst().exposureId(),second.items().getFirst().exposureId());
        verify(exposures).logWithEvidence(eq(1L),eq("feed"),anyString(),eq(first.items()),isNull(),eq(choice));
        clearInvocations(exposures,shadow);
        when(ranks.preview(anyLong(),anyList(),anyString(),nullable(String.class))).thenReturn(choice);
        var diagnostic = orchestrator.recommend(request,true);
        assertFalse(diagnostic.items().isEmpty());
        assertNull(diagnostic.items().getFirst().exposureId());
        verifyNoInteractions(exposures,shadow);
        doThrow(com.recsys.platform.web.PersonalRequests.unavailable()).when(exposures)
                .logWithEvidence(eq(1L),eq("feed"),anyString(),anyList(),isNull(),eq(choice));
        var failure=assertThrows(com.recsys.platform.web.PublicHttpException.class,()->orchestrator.recommend(request));
        assertEquals(503,failure.getStatusCode().value());
        verifyNoInteractions(cache);
    }
    @Test void dependencyExceptionPropagatesForDurablePathAndLegacyFallbackStaysCompatible() {
        when(experiments.assign(1,"feed")).thenThrow(new IllegalStateException("test outage"));
        assertThrows(IllegalStateException.class,()->orchestrator.naturalCandidates(request));
        assertTrue(orchestrator.recommend(request).items().isEmpty());verifyNoInteractions(exposures);
    }
}
