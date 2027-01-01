package com.recsys.recengine.personal;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.common.personal.PersonalIdentity;
import com.recsys.common.rank.RankedItem;
import com.recsys.common.dto.*;
import com.recsys.common.personal.Preferences;
import com.recsys.common.query.QueryUnderstandingService;
import com.recsys.common.recall.*;
import com.recsys.rank.*;
import com.recsys.recengine.*;
import com.recsys.recengine.content.ContentGateway;
import com.recsys.recengine.coldstart.ColdStartDetector;
import com.recsys.recengine.experiment.*;
import com.recsys.recengine.filter.SeenItemsFilter;
import com.recsys.recengine.rerank.*;
import com.recsys.content.Item;
import com.recsys.rank.FeatureAssembler;
import com.recsys.rank.MultiObjectivePolicy;
import com.recsys.recengine.rerank.RerankCandidate;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import java.nio.file.Path;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 实际五头推理与整组回退。用显式夹具替代特征清单读取，不接触共享 Redis。 */
class ObjectivePilotIT {
    private void checkPipeline(ObjectivePilot.Target target,ObjectivePilot.Target disabled,
                               List<RankedItem> rows,Map<Long,Item> items,SimpleMeterRegistry registry) {
        var props=new RecEngineProperties();
        var ranks=mock(RankRouter.class);
        var pre=mock(PreRankService.class);
        var seen=mock(SeenItemsFilter.class);
        var recall=mock(RecallService.class);
        var experiments=mock(ExperimentService.class);
        var cache=mock(RecCache.class);
        var logger=mock(ExposureLogger.class);
        var content=mock(ContentGateway.class);
        var shadow=mock(ShadowRankRunner.class);
        var req=new RecommendRequest(1,6,"feed");
        when(experiments.freeze("trial")).thenReturn(experiments);
        when(experiments.pinnedVersion()).thenReturn("trial");
        when(experiments.assign(1,"feed")).thenReturn(new ExperimentDecision());
        when(seen.snapshot(1)).thenReturn(Optional.of(Set.of()));
        when(recall.recall(any())).thenReturn(rows.stream().map(r->new RecallItem(r.itemId(),1,RecallChannel.HOT)).toList());
        when(pre.preRank(eq(1L),anyList(),anyMap(),eq("feed"))).thenAnswer(c->c.getArgument(1));
        when(ranks.rankWithEvidence(eq(1L),anyList(),eq("feed"),isNull())).thenReturn(
                new RankRouter.Decision(List.copyOf(rows),"v1","rule","ok","v1"));
        when(content.requiredItems(anyList())).thenReturn(items);
        var engine=new RecommendOrchestrator(recall,ranks,pre,shadow,content,cache,props,experiments,
                new RerankRouter(List.of(new DiversityReranker(props))),logger,mock(ColdStartDetector.class),seen,
                mock(QueryUnderstandingService.class),mock(PersonalizationScorer.class),mock(RecScoreCalibrator.class),
                mock(FtrlScorer.class),mock(BanditScorer.class),mock(DynamicTuningService.class),mock(TraceIds.class),registry);
        var prefs=new Preferences.Snapshot(1,1,true,true,false,List.of());
        var baseline=engine.personalCandidates(req,"trial",new PersonalRanking(prefs,Set::copyOf));
        var fallback=engine.personalCandidates(req,"trial",new PersonalRanking(prefs,Set::copyOf,SessionInterestScorer.NONE,disabled));
        var actual=engine.personalCandidates(req,"trial",new PersonalRanking(prefs,Set::copyOf,SessionInterestScorer.NONE,target));
        assertEquals("NOT_READY",fallback.objectives().outcome());
        assertEquals(baseline.response().items(),fallback.response().items());
        assertEquals(6,fallback.response().items().size());
        assertTrue(actual.objectives().applied());
        assertEquals(4,actual.response().items().size());
        for(var item:actual.response().items()) {
            assertNull(item.exposureId());
            // 外部响应沿用四位小数，内部证据需保留原始计算精度。
            double raw=actual.objectives().scores().get(item.itemId()).total();
            assertEquals(Math.round(raw*10000d)/10000d,item.score());
        }
        verifyNoInteractions(cache,shadow,logger);
    }

    @Test @SuppressWarnings("unchecked") void wholeBatchAndFallback() throws Exception {
        String dir=System.getProperty("objective.dir"),pin=System.getProperty("objective.sha256");
        var header=new ObjectMapper().readTree(Path.of(dir,"objectives.json").toFile());
        String version=header.get("features").asText(),scope=header.get("scope").asText();
        var redis=mock(StringRedisTemplate.class);
        ValueOperations<String,String> ops=mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.get("rec:"+version+":manifest")).thenReturn(
                "v2|"+header.get("dataset").asText()+"|1|1|1|1|1|"+"0".repeat(64));
        var registry=new SimpleMeterRegistry();
        var p=PersonalIdentity.fromClaims(scope,"issuer","org","user","app",null);
        var rows=new ArrayList<RankedItem>();
        var items=new HashMap<Long,Item>();
        for(long i=1;i<=6;i++) {
            var dense=new LinkedHashMap<String,Double>();
            for(String name:FeatureAssembler.FEATURE_ORDER) dense.put(name,i*.1);
            rows.add(new RankedItem(i,.3,dense));
            items.put(i,new Item(i,"Item "+i,i<5?"a":"b",List.of(),"",1));
        }
        assertThrows(IllegalArgumentException.class,()->new ObjectivePilot(scope,dir,pin,version,true,redis,registry));
        try(var pilot=new ObjectivePilot(scope,dir,pin,version,false,redis,registry);
            var missing=new ObjectivePilot(scope,dir,"0".repeat(64),version,false,redis,registry)) {
            try(var stale=new ObjectivePilot(scope,dir,pin,scope+":"+UUID.randomUUID(),false,redis,registry)) {
                assertEquals("NOT_READY",stale.target(p,null,1).evaluate(rows,items,Set.of()).outcome());
            }
            var target=pilot.target(p,null,1);
            var broken=new ObjectivePilot.Target(pin,target.policy(),r->Map.of(1L,
                    new MultiObjectivePolicy.Heads(.5,.5,Double.NaN,.5,.5)),Map.of(),registry);
            var invalidPage=broken.evaluate(rows,items,Set.of());
            assertEquals("FAILED",invalidPage.outcome());
            assertTrue(invalidPage.scores().isEmpty());
            checkPipeline(target,missing.target(p,null,1),rows,items,registry);
            var decision=target.evaluate(rows,items,Set.of(1L));
            assertTrue(decision.applied());assertEquals(6,decision.scores().size());
            assertEquals(.1,decision.scores().get(1L).repeat());
            var sorted=rows.stream().map(row->new RerankCandidate(row.itemId(),row.score())).toList();
            assertEquals(List.of(1L,2L,5L,6L),target.cap(sorted,items).stream().map(RerankCandidate::itemId).toList());
            assertEquals("NOT_READY",missing.target(p,null,1).evaluate(rows,items,Set.of()).outcome());
            assertEquals("INCOMPLETE",target.evaluate(rows,items,null).outcome());
            var shortBatch=new ObjectivePilot.Target(pin,target.policy(),r->Map.of(1L,
                    new MultiObjectivePolicy.Heads(.5,.5,.5,.5,.5)),Map.of(),registry);
            assertFalse(shortBatch.evaluate(rows,items,Set.of()).applied());
            rows.add(new RankedItem(7,.3,Map.of()));
            var invalid=target.evaluate(rows,items,Set.of());
            assertEquals("FAILED",invalid.outcome());assertTrue(invalid.scores().isEmpty());
        } finally { registry.close(); }
    }
}
