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
@EnabledIfSystemProperty(named="cvr.output",matches=".+")
class CvrScoringProcessIT {

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON=new com.fasterxml.jackson.databind.ObjectMapper();
    private static Path output;
    private static final long PID=ProcessHandle.current().pid();

    private static AdProperties properties(Path dir, String pin) throws Exception {
        var props=new AdProperties();
        var cfg=props.getCvr();
        Path manifest=dir.resolve("manifest.json");
        cfg.setManifestPath(manifest.toString());
        assertEquals(pin,HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(manifest))));
        cfg.setManifestSha256(pin);
        cfg.setModelPath(dir.resolve("model_dfm_cvr.onnx").toString());
        cfg.setSchemaPath(dir.resolve("dfm_cvr_schema.json").toString());
        cfg.setVocabPath(dir.resolve("dfm_cvr_category_vocab.json").toString());
        cfg.setEnabled(true);

        return props;
    }

    @Test void isolated() throws Exception {
        output=Path.of(System.getProperty("cvr.output"));
        var dir=Path.of(System.getProperty("dfm.test.bundle"));
        var pin=System.getProperty("cvr.pin");
        var props=properties(dir,pin);
        switch(System.getProperty("cvr.step")) {
            case "bundle" -> {
                var service=new IsolatedCvrHostsIT.SyntheticSession(props);
                try {
                    var inputs=JSON.readTree(output.resolve("inputs.json").toFile());
                    float[][] dense=JSON.treeToValue(inputs.required("dense"),float[][].class);
                    long[][] sparse=JSON.treeToValue(inputs.required("sparse"),long[][].class);
                    for(int n:List.of(1,3,32)) {
                        float[] scores=ReflectionTestUtils.invokeMethod(service,"predict",Arrays.copyOf(dense,n),Arrays.copyOf(sparse,n));
                        assertEquals(n,scores.length);
                        save("java-"+n,scores);
                    }
                } finally { service.close(); }
                props.getCvr().setManifestSha256("0".repeat(64));
                assertThrows(IllegalStateException.class,()->DfmCvrService.verifyCandidate(props.getCvr()));
                props.getCvr().setManifestSha256(pin);
                for(String fault:List.of("signature","damaged","vocab","external")) {
                    var bad=output.resolve(fault);
                    var wrong=properties(bad,Files.readString(bad.resolve("pin")));
                    var failure=assertThrows(Exception.class,()->DfmCvrService.verifyCandidate(wrong.getCvr()));
                    save(fault+"-error",failure.getClass().getName());
                }
                DfmCvrService.verifyCandidate(props.getCvr());
                save("verified",pin);
            }
            case "hosts" -> {
                exercise(props,false);
                var child=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                        "-XX:ActiveProcessorCount=2","-Dcvr.owner="+System.getProperty("cvr.owner"),"-cp",System.getProperty("surefire.test.class.path",System.getProperty("java.class.path")),
                        CvrScoringProcessIT.class.getName(),output.toString(),dir.toString(),pin).inheritIO().start();
                try {
                    long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(180);
                    while(!Files.exists(output.resolve("port")) && child.isAlive() && System.nanoTime()<end) Thread.sleep(25);
                    int port=Integer.parseInt(Files.readString(output.resolve("port")));
                    var channel=ManagedChannelBuilder.forAddress("127.0.0.1",port).usePlaintext().build();
                    try {
                        var gateway=new GrpcAdServingGateway();
                        ReflectionTestUtils.setField(gateway,"stub",AdServingServiceGrpc.newBlockingStub(channel)
                                .withDeadlineAfter(180,TimeUnit.SECONDS));
                        requests(props,gateway);
                    } finally { channel.shutdownNow().awaitTermination(5,TimeUnit.SECONDS); }
                    assertTrue(child.waitFor(60,TimeUnit.SECONDS));
                    assertEquals(0,child.exitValue());
                    save("engine",Map.of("pid",PID,"server",child.pid(),"port",port));
                } finally { if(child.isAlive()) child.destroyForcibly().waitFor(); }
            }
            case "reject-online" -> {
                DfmCvrService.verifyCandidate(props.getCvr());
                var online=new DfmCvrService(mock(FeatureService.class),mock(ContentService.class),props);
                try {
                    online.load();
                    save("formal",Map.of("pin",pin,"enabled",props.getCvr().isEnabled(),"ready",online.isReady(),
                            "version",online.version()));
                    assertFalse(online.isReady());
                    props.getCvr().setEnabled(false);
                    online.load();
                    assertFalse(online.isReady());
                } finally { online.close(); }
                DfmCvrService.verifyCandidate(props.getCvr());
                exercise(props,false);
            }
            default -> throw new IllegalArgumentException();
        }
    }

    /** 远端评分只监听回环随机端口。引擎 JVM 在每轮请求前后与评分 JVM 同步。 */
    public static void main(String[] args) throws Exception {
        output=Path.of(args[0]);
        exercise(properties(Path.of(args[1]),args[2]),true);
    }

    private static void save(String key,Object value) throws Exception {
        Files.write(output.resolve(key+".json"),JSON.writeValueAsBytes(value),StandardOpenOption.CREATE_NEW);
    }

    private static void await(String key) throws Exception {
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(120);
        while(!Files.exists(output.resolve(key)) && System.nanoTime()<end) Thread.sleep(10);
        assertTrue(Files.exists(output.resolve(key)),key);
    }

    private static void requests(AdProperties cfg,AdServingGateway gateway) throws Exception {
        var query=mock(QueryUnderstandingService.class);
        when(query.parse("test",42L)).thenReturn(new StructuredQuery("test","test",null,null,null,null));
            var orchestrator=new SearchAdsOrchestrator(query,mock(ExperimentService.class),gateway,cfg,mock(TraceIds.class));
            var mvc=MockMvcBuilders.standaloneSetup(new SearchAdsController(orchestrator,mock(FeedOrchestrator.class))).build();

        for(int i=0;i<3;i++) {
            await("ready"+i);
            for(int j=0;j<100;j++) mvc.perform(get("/api/search-ads").param("q","test").param("userId","42")).andExpect(status().isOk());
            Files.createFile(output.resolve("done"+i));
        }
    }

    private static void exercise(AdProperties cfg,boolean rpc) throws Exception {
        cfg.getCvr().setEnabled(true);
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
        var service=new IsolatedCvrHostsIT.SyntheticSession(cfg);
        var auction=mock(BiddingService.class);
        var log=mock(AdEventLogger.class);
        var meters=new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        var pipeline=new AdPipeline(recall,relevance,pacing,auction,log,mock(AdCatalogReader.class),rank,cfg,meters,
                mock(AntiFraudService.class),mock(AdEmbeddingSimilarity.class),mock(CreativeSelector.class),targeting,
                mock(GuaranteedDeliveryService.class),service,mock(UpliftService.class),
                new UpliftAssignmentService(null,null,cfg),mock(AdOutcomeService.class));
        ReflectionTestUtils.setField(pipeline,"supplier",rpc?"recsys-ad-serving":"recsys-rec-engine");
        io.grpc.Server server=null;

        var captured=org.mockito.ArgumentCaptor.<Map<Long,Double>>captor();
        try {
            var gateway=new InProcessAdServingGateway(pipeline);
            var orchestrator=new SearchAdsOrchestrator(query,mock(ExperimentService.class),gateway,cfg,mock(TraceIds.class));
            var mvc=MockMvcBuilders.standaloneSetup(new SearchAdsController(orchestrator,mock(FeedOrchestrator.class))).build();
            String mode=rpc?"grpc":"in-process";
            if(rpc) {
                server=NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1",0))
                        .addService(new AdServingGrpcService(pipeline,mock(AdReportStatsRepository.class))).build().start();
                Files.writeString(output.resolve("port.tmp"),Integer.toString(server.getPort()));
                Files.move(output.resolve("port.tmp"),output.resolve("port"),StandardCopyOption.ATOMIC_MOVE);
            }
            var scores=service.pcvr(42,List.of(1L,2L));
            assertEquals(2,scores.size());
            save(mode,Map.of("pid",PID,"port",rpc?server.getPort():0,"pin",service.version(),
                    "scores",List.of(scores.get(1L),scores.get(2L))));
            for(int i=0;i<3;i++) {
                cfg.getCvr().setEnabled(i==1);
                if(rpc) {
                    Files.createFile(output.resolve("ready"+i));
                    await("done"+i);
                } else {
                    for(int j=0;j<100;j++) mvc.perform(get("/api/search-ads").param("q","test").param("userId","42")).andExpect(status().isOk());
                }
                Files.writeString(output.resolve(mode+"-"+i+".prom"),meters.scrape(),StandardOpenOption.CREATE_NEW);
            }
            verify(auction,times(300)).auction(eq(rows),anyMap(),captured.capture(),anyMap(),anyMap(),anyMap(),any(),anyInt(),anyDouble(),any());
            verifyNoInteractions(log);
            verify(pacing,times(300)).filterBudget(rows);
            verifyNoMoreInteractions(pacing);
            save(mode+"-auction",captured.getAllValues().stream().map(x->List.of(x.get(1L),x.get(2L))).toList());
        } finally {
            if(server!=null) server.shutdownNow().awaitTermination(5,TimeUnit.SECONDS);
            service.close();
            meters.close();
        }
    }
}
