package com.recsys.ad;

import com.recsys.adserving.grpc.AdServingGrpcService;
import com.recsys.adserving.report.AdReportStatsRepository;
import com.recsys.common.ad.*;
import com.recsys.common.feature.FeatureService;
import com.recsys.common.query.QueryUnderstandingService;
import com.recsys.common.query.StructuredQuery;
import com.recsys.common.rank.RankedItem;
import com.recsys.content.ContentService;
import com.recsys.proto.ad.v1.AdServingServiceGrpc;
import com.recsys.rank.RankRouter;
import com.recsys.recengine.*;
import com.recsys.recengine.ad.*;
import com.recsys.recengine.experiment.ExperimentService;
import io.grpc.ManagedChannelBuilder;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.micrometer.prometheus.PrometheusConfig;
import io.micrometer.prometheus.PrometheusMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.net.InetSocketAddress;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 两个隔离评分宿主均执行真实 ONNX。竞价在入参处截断，不发广告、不记行为、不接预算库。 */
@EnabledIfSystemProperty(named="dfm.host.output",matches=".+")
class IsolatedCvrHostsIT {
    /** 仅测试类路径允许已验证的合成候选参加隔离评分。生产服务继续拒绝同一清单。 */
    static final class SyntheticSession extends DfmCvrService {
        private final AdProperties.Cvr config;

        SyntheticSession(AdProperties props) throws Exception {
            super(mock(FeatureService.class),mock(ContentService.class),props);
            config=props.getCvr();
            assertEquals("SYNTHETIC",new com.fasterxml.jackson.databind.ObjectMapper()
                    .readTree(Path.of(config.getManifestPath()).toFile()).required("mode").asText());
            ReflectionTestUtils.invokeMethod(this,"verify",config,false);
            assertFalse(super.isReady());
        }

        @Override public boolean isReady() {
            return config.isEnabled() && config.getManifestSha256().equals(version());
        }
    }

    @Test void compareLocalAndGrpcWithTheSameFrozenCandidate() throws Exception {
        Path dir=Path.of(System.getProperty("dfm.test.bundle"));
        Path output=Files.createDirectory(Path.of(System.getProperty("dfm.host.output")));
        var props=new AdProperties();
        var cfg=props.getCvr();
        Path manifest=dir.resolve("manifest.json");
        cfg.setManifestPath(manifest.toString());
        cfg.setManifestSha256(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(manifest))));
        cfg.setModelPath(dir.resolve("model_dfm_cvr.onnx").toString());
        cfg.setSchemaPath(dir.resolve("dfm_cvr_schema.json").toString());
        cfg.setVocabPath(dir.resolve("dfm_cvr_category_vocab.json").toString());
        cfg.setEnabled(true);
        var online=new DfmCvrService(mock(FeatureService.class),mock(ContentService.class),props);
        try {
            online.load();
            assertFalse(online.isReady());
        } finally { online.close(); }
        var first=exercise(props,output,false);
        var second=exercise(props,output,true);
        assertEquals(first,second);
        assertNotEquals(first.get(1L),first.get(2L));
        double probe=new com.fasterxml.jackson.databind.ObjectMapper().readTree(manifest.toFile()).required("probe").doubleValue();
        assertEquals(probe,first.get(1L),1e-5);
    }

    private Map<Long,Double> exercise(AdProperties cfg,Path output,boolean rpc) throws Exception {
        var query=mock(QueryUnderstandingService.class);
        when(query.parse("test",42L)).thenReturn(new StructuredQuery("test","test",null,null,null,null));
        var a=mock(AdCandidate.class);
        var b=mock(AdCandidate.class);
        when(a.itemId()).thenReturn(1L);
        when(b.itemId()).thenReturn(2L);
        var rows=List.of(a,b);
        var recall=mock(AdRecallService.class);
        var relevance=mock(RelevanceGate.class);
        var pacing=mock(PacingService.class);
        var targeting=mock(AudienceTargeting.class);
        when(recall.recall(any())).thenReturn(rows);
        when(relevance.filter(rows)).thenReturn(rows);
        when(pacing.filterBudget(rows)).thenReturn(rows);
        when(targeting.filter(42,rows)).thenReturn(rows);
        var rank=mock(RankRouter.class);
        when(rank.rank(eq(42L),anyList(),anyString())).thenReturn(List.of(
                new RankedItem(1,.1,Map.of("pCVR",.2)),new RankedItem(2,.1,Map.of("pCVR",.3))));
        var service=new SyntheticSession(cfg);
        var auction=mock(BiddingService.class);
        var log=mock(AdEventLogger.class);
        doCallRealMethod().when(log).logImpressions(any(),any(),eq(42L),eq(List.of()),any());
        var meters=new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        var pipeline=new AdPipeline(recall,relevance,pacing,auction,log,mock(AdCatalogReader.class),rank,cfg,meters,
                mock(AntiFraudService.class),mock(AdEmbeddingSimilarity.class),mock(CreativeSelector.class),targeting,
                mock(GuaranteedDeliveryService.class),service,mock(UpliftService.class),
                new UpliftAssignmentService(null,null,cfg),mock(AdOutcomeService.class));
        ReflectionTestUtils.setField(pipeline,"supplier",rpc?"recsys-ad-serving":"recsys-rec-engine");
        io.grpc.Server server=null;
        io.grpc.ManagedChannel channel=null;
        try {
            AdServingGateway gateway=new InProcessAdServingGateway(pipeline);
            if(rpc) {
                server=NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1",0))
                        .addService(new AdServingGrpcService(pipeline,mock(AdReportStatsRepository.class))).build().start();
                channel=ManagedChannelBuilder.forAddress("127.0.0.1",server.getPort()).usePlaintext().build();
                gateway=new GrpcAdServingGateway();
                ReflectionTestUtils.setField(gateway,"stub",AdServingServiceGrpc.newBlockingStub(channel)
                        .withDeadlineAfter(30,TimeUnit.SECONDS));
            }
            var orchestrator=new SearchAdsOrchestrator(query,mock(ExperimentService.class),gateway,cfg,mock(TraceIds.class));
            var mvc=MockMvcBuilders.standaloneSetup(new SearchAdsController(orchestrator,mock(FeedOrchestrator.class))).build();
            var prefix=rpc?"grpc":"in-process";
            var expected=Map.<Long,Double>of();
            // 保留原单次探针，扩展组固定每个状态一百次，并逐一验证进入竞价的候选。
            int repeats=Boolean.getBoolean("batch2.repeat")?100:1;
            for(int i=0;i<3;i++) {
                cfg.getCvr().setEnabled(i==1);
                if(i==1) {
                    expected=service.pcvr(42,List.of(1L,2L));
                    assertEquals(2,expected.size());
                    assertTrue(expected.values().stream().allMatch(v->Double.isFinite(v) && v>=0 && v<=1));
                }
                for(int j=0;j<repeats;j++) mvc.perform(get("/api/search-ads").param("q","test").param("userId","42")).andExpect(status().isOk());
                Files.writeString(output.resolve(prefix+"-"+i+".prom"),meters.scrape(),StandardOpenOption.CREATE_NEW);
            }
            verify(auction,times(2*repeats)).auction(eq(rows),anyMap(),eq(Map.of(1L,.2,2L,.3)),anyMap(),anyMap(),
                    anyMap(),any(),anyInt(),anyDouble(),any());
            verify(auction,times(repeats)).auction(eq(rows),anyMap(),eq(expected),anyMap(),anyMap(),anyMap(),any(),anyInt(),anyDouble(),any());
            verify(log,times(3*repeats)).logImpressions(any(),any(),eq(42L),eq(List.of()),any());
            verifyNoMoreInteractions(log);
            verify(pacing,times(3*repeats)).filterBudget(rows);
            verifyNoMoreInteractions(pacing);
            return expected;
        } finally {
            if(channel!=null) channel.shutdownNow().awaitTermination(5,TimeUnit.SECONDS);
            if(server!=null) server.shutdownNow().awaitTermination(5,TimeUnit.SECONDS);
            service.close();
            meters.close();
        }
    }
}
