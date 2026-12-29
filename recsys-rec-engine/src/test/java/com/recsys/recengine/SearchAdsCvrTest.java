package com.recsys.recengine;

import com.recsys.ad.*;
import com.recsys.common.ad.*;
import com.recsys.common.query.QueryUnderstandingService;
import com.recsys.common.query.StructuredQuery;
import com.recsys.common.rank.RankedItem;
import com.recsys.rank.RankRouter;
import com.recsys.recengine.ad.InProcessAdServingGateway;
import com.recsys.recengine.experiment.ExperimentService;
import io.micrometer.prometheus.PrometheusConfig;
import io.micrometer.prometheus.PrometheusMeterRegistry;
import org.springframework.test.util.ReflectionTestUtils;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** V21 从隔离 HTTP 接口到实际竞价入参，禁用采集、日志写入、预算扣减和真实库。 */
class SearchAdsCvrTest {
    @Test void candidateScoresReachAuctionWithPerItemFallback() throws Exception {
        var query = mock(QueryUnderstandingService.class);
        when(query.parse("test", 42L)).thenReturn(new StructuredQuery("test", "test", null, null, null, null));
        var a = mock(AdCandidate.class);
        var b = mock(AdCandidate.class);
        when(a.itemId()).thenReturn(1L);
        when(b.itemId()).thenReturn(2L);
        var rows = List.of(a,b);
        var recall = mock(AdRecallService.class);
        var relevance = mock(RelevanceGate.class);
        var pacing = mock(PacingService.class);
        var targeting = mock(AudienceTargeting.class);
        when(recall.recall(any())).thenReturn(rows);
        when(relevance.filter(rows)).thenReturn(rows);
        when(pacing.filterBudget(rows)).thenReturn(rows);
        when(targeting.filter(42, rows)).thenReturn(rows);
        var rank = mock(RankRouter.class);
        when(rank.rank(eq(42L), anyList(), anyString())).thenReturn(List.of(
                new RankedItem(1, .1, Map.of("pCVR", .2)), new RankedItem(2, .1, Map.of("pCVR", .3))));
        var cfg = new AdProperties();
        var service = mock(DfmCvrService.class);
        var auction = mock(BiddingService.class);
        var meters = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        var pipeline = new AdPipeline(recall, relevance, pacing, auction, mock(AdEventLogger.class),
                mock(AdCatalogReader.class), rank, cfg, meters, mock(AntiFraudService.class), mock(AdEmbeddingSimilarity.class),
                mock(CreativeSelector.class), targeting, mock(GuaranteedDeliveryService.class), service,
                mock(UpliftService.class), new UpliftAssignmentService(null, null, cfg), mock(AdOutcomeService.class));
        ReflectionTestUtils.setField(pipeline, "supplier", "recsys-rec-engine");
        var orchestrator = new SearchAdsOrchestrator(query, mock(ExperimentService.class),
                new InProcessAdServingGateway(pipeline), cfg, mock(TraceIds.class));
        var mvc = MockMvcBuilders.standaloneSetup(new SearchAdsController(orchestrator, mock(FeedOrchestrator.class))).build();
        for (int i = 0; i < 3; i++) {
            cfg.getCvr().setEnabled(i > 0);
            when(service.isReady()).thenReturn(i == 2);
            when(service.pcvr(eq(42L), anyList())).thenReturn(Map.of(1L, .8, 2L, Double.NaN));
            mvc.perform(get("/api/search-ads").param("q","test").param("userId","42")).andExpect(status().isOk());
            if (i == 0) {
                String text = meters.scrape();
                assertTrue(text.contains("recsys_ad_cvr_candidate_total{"));
                assertTrue(text.contains("recsys_ad_uplift_candidate_total{"));
                if (System.getProperty("cvr.test.metrics") != null) {
                    java.nio.file.Files.writeString(java.nio.file.Path.of(System.getProperty("cvr.test.metrics")),
                            text, java.nio.file.StandardOpenOption.CREATE_NEW);
                }
            }
        }
        verify(auction,times(2)).auction(eq(rows), anyMap(), eq(Map.of(1L,.2,2L,.3)), anyMap(), anyMap(),
                anyMap(), any(), anyInt(), anyDouble(), any());
        verify(auction).auction(eq(rows), anyMap(), eq(Map.of(1L,.8,2L,.3)), anyMap(), anyMap(),
                anyMap(), any(), anyInt(), anyDouble(), any());
        assertEquals(1, meters.get("recsys.ad.cvr.candidate").tag("source", "dfm").counter().count());
        assertEquals(1, meters.get("recsys.ad.cvr.candidate").tag("reason", "missing_score").counter().count());
        assertEquals(6, meters.get("recsys.ad.uplift.candidate").tag("mode", "disabled").counter().count());
    }
}
