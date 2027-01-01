package com.recsys.recengine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.common.dto.*;
import com.recsys.common.query.QueryUnderstandingService;
import com.recsys.common.rank.RankedItem;
import com.recsys.common.recall.*;
import com.recsys.platform.web.PublicHttpException;
import com.recsys.rank.*;
import com.recsys.recengine.content.ContentGateway;
import com.recsys.recengine.coldstart.ColdStartDetector;
import com.recsys.recengine.experiment.*;
import com.recsys.recengine.filter.*;
import com.recsys.recengine.rerank.*;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.*;
import java.nio.file.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.LongStream;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 固定来源候选，以实际编排、Redis 和并发请求区分候选合并与交付合并。 */
final class FeedbackCacheProbe {
    static void run(StringRedisTemplate redis) throws Exception {
        interleave(redis,null,null,false);
    }

    /** 双进程共用相同候选与排序输入，旧的单实例八请求验证保持独立。 */
    static void interleave(StringRedisTemplate redis,RecCache supplied,Path dir,boolean old) throws Exception {
        // 消费链路在确认缓存命中后再点击一次，提供第五件可替补物品，排除全看完兜底。
        boolean consumer=dir!=null && Files.exists(dir.resolve("consumer"));
        long user=90007;
        var req=new RecommendRequest(user,3,"feed");
        var source=consumer?new ReplicaSeenItemsSource(redis,"cache-test"):new ReplicaSeenItemsSource(redis);
        var props=new RecEngineProperties();
        props.getCache().setFeedbackGenerations(true);
        props.getCache().setCoalesceWaitMs(2000);
        props.getCache().setStrictFreshness(true);
        var metrics=new SimpleMeterRegistry();
        var cache=supplied!=null?supplied:new RecCache(redis,new ObjectMapper(),props,metrics);
        var recall=mock(RecallService.class);
        var pre=mock(PreRankService.class);
        var rank=mock(RankRouter.class);
        var rerank=mock(RerankRouter.class);
        var experiments=mock(ExperimentService.class);
        var exposures=mock(ExposureLogger.class);
        var count=new AtomicInteger();
        var entered=new CountDownLatch(1);
        var resume=new CountDownLatch(1);
        when(experiments.assign(user,"feed")).thenAnswer(call->new ExperimentDecision());
        when(recall.recall(any())).thenAnswer(call->{
            if(count.incrementAndGet()==1) { entered.countDown();assertTrue(resume.await(10,TimeUnit.SECONDS)); }
            return LongStream.rangeClosed(1,consumer?5:4).mapToObj(i->new RecallItem(i,1,RecallChannel.HOT)).toList();
        });
        when(pre.preRank(eq(user),anyList(),anyMap(),eq("feed"))).thenAnswer(call->call.getArgument(1));
        when(rank.rank(eq(user),anyList(),eq("feed"),nullable(String.class))).thenAnswer(call->
                call.<List<Long>>getArgument(1).stream().map(i->new RankedItem(i,.5,Map.of())).toList());
        boolean before=dir!=null && Files.exists(dir.resolve("before-review"));
        when(rerank.rerank(anyString(),anyList(),any())).thenAnswer(call->{
            if(before && old && !Files.exists(dir.resolve("paused"))) {
                Files.createFile(dir.resolve("paused"));
                // A 持有旧请求。B 取得旧反馈基线后，A 才通知父进程向真实消费者投递。
                if (consumer) {
                    CandidateMultiInstanceIT.waitFor(dir.resolve("baseline"));
                    Files.createFile(dir.resolve("requested-1"));
                }
                CandidateMultiInstanceIT.waitFor(dir.resolve("advanced"));
            }
            return call.<List<RerankCandidate>>getArgument(1).stream().map(RerankCandidate::itemId).sorted().limit(3)
                        .map(i->new RecommendItem(i,.5,List.of("HOT"),"test")).toList();
        });
        var orchestrator=new RecommendOrchestrator(recall,rank,pre,mock(ShadowRankRunner.class),mock(ContentGateway.class),
                cache,props,experiments,rerank,exposures,mock(ColdStartDetector.class),new SeenItemsFilter(source),
                mock(QueryUnderstandingService.class),mock(PersonalizationScorer.class),mock(RecScoreCalibrator.class),
                mock(FtrlScorer.class),mock(BanditScorer.class),mock(DynamicTuningService.class),mock(TraceIds.class),metrics);
        assertThrows(IllegalStateException.class,()->orchestrator.selectInputs("","legacy","","test",Optional.empty(),Optional.empty(),null));
        orchestrator.selectInputs("","legacy","cache-test","test",Optional.empty(),Optional.empty(),null);
        if(dir!=null) {
            resume.countDown();
            if(old) {
                if(before) {
                    try {
                        var stale=orchestrator.recommend(req);
                        if(ids(stale).contains(1L)) Files.createFile(dir.resolve("stale"));
                        fail("已换代的旧页不应交付");
                    } catch(PublicHttpException unavailable) {
                        assertEquals(503,unavailable.getStatusCode().value());
                    }
                    verifyNoInteractions(exposures);
                } else assertEquals(List.of(1L,2L,3L),ids(orchestrator.recommend(req)));
                Files.createFile(dir.resolve("late"));
            } else {
                CandidateMultiInstanceIT.waitFor(dir.resolve("paused"));
                var previous=source.generation(user).orElseThrow();
                if (consumer) {
                    Files.createFile(dir.resolve("baseline"));
                    CandidateMultiInstanceIT.waitFor(dir.resolve("projected-1"));
                } else CandidateMultiInstanceIT.advance(dir,redis,user,1L);
                assertEquals(previous.generation()+1,source.generation(user).orElseThrow().generation());
                assertEquals(List.of(2L,3L,4L),ids(orchestrator.recommend(req)));
                Files.createFile(dir.resolve("advanced"));
                CandidateMultiInstanceIT.waitFor(dir.resolve("late"));
            }
            var issued=new ArrayList<String>();
            for(int round=0;round<20;round++) {
                int turn=2*round+(old?0:1);
                if(turn>0) CandidateMultiInstanceIT.waitFor(dir.resolve("turn"+(turn-1)));
                var page=orchestrator.recommend(req);
                assertEquals(List.of(2L,3L,4L),ids(page));
                for(var item:page.items()) issued.add(Objects.requireNonNull(item.exposureId()));
                Files.createFile(dir.resolve("turn"+turn));
            }
            assertEquals(1,count.get());
            // 切到一个没有缓存的代，两个 JVM 各发八个同用户请求，各自最多回源一次。
            CandidateMultiInstanceIT.waitFor(dir.resolve("turn39"));
            if(consumer) {
                var previous=source.generation(user).orElseThrow();
                if(old) Files.createFile(dir.resolve("requested-2"));
                CandidateMultiInstanceIT.waitFor(dir.resolve("pending"));
                // 无提示对照。副本仍在旧代，16 次请求都应命中尚含物品 2 的旧页。
                concurrentPages(orchestrator,req,dir,old,"pending",List.of(2L,3L,4L),issued);
                assertEquals(1,count.get());
                assertEquals(previous,source.generation(user).orElseThrow());
                Files.createFile(dir.resolve(old?"pendingDoneA":"pendingDoneB"));
                // 只有提示发生变化。两个进程都不能复用旧页，每个进程最多补算一次。
                CandidateMultiInstanceIT.waitFor(dir.resolve("hinted"));
                concurrentPages(orchestrator,req,dir,old,"hinted",List.of(3L,4L,5L),issued);
                assertTrue(count.get()<=2);
                assertEquals(previous,source.generation(user).orElseThrow());
                Files.createFile(dir.resolve(old?"hintedDoneA":"hintedDoneB"));
                CandidateMultiInstanceIT.waitFor(dir.resolve("projected-2"));
                assertEquals(previous.generation()+1,source.generation(user).orElseThrow().generation());
            } else if(old) {
                CandidateMultiInstanceIT.advance(dir,redis,user,22L);
            }
            int beforeFresh=count.get();
            if(old) Files.createFile(dir.resolve("fresh"));
            CandidateMultiInstanceIT.waitFor(dir.resolve("fresh"));
            concurrentPages(orchestrator,req,dir,old,"fresh",consumer?List.of(3L,4L,5L):List.of(2L,3L,4L),issued);
            assertTrue(count.get()<=beforeFresh+1);
            Files.createFile(dir.resolve(old?"doneA":"doneB"));
            CandidateMultiInstanceIT.waitFor(dir.resolve(old?"doneB":"doneA"));
            // 集合基数与元数据矛盾时，两个实例都必须拒绝命中现存候选。
            if(old) {
                redis.opsForHash().put(com.recsys.common.constant.RedisKeys.seenGeneration(user),"members","999");
                Files.createFile(dir.resolve("damaged"));
            }
            CandidateMultiInstanceIT.waitFor(dir.resolve("damaged"));
            assertEquals(503,assertThrows(PublicHttpException.class,()->orchestrator.recommend(req)).getStatusCode().value());
            Files.createFile(dir.resolve(old ? "rejectedA" : "rejectedB"));
            CandidateMultiInstanceIT.waitFor(dir.resolve(old ? "rejectedB" : "rejectedA"));
            if (old) {
                var keys = com.recsys.common.constant.RedisKeys.seenGeneration(user);
                var members = redis.opsForSet().size(com.recsys.common.constant.RedisKeys.seenItems(user));
                redis.opsForHash().put(keys, "members", Long.toString(Objects.requireNonNull(members)));
                Files.createFile(dir.resolve("repaired"));
            }
            CandidateMultiInstanceIT.waitFor(dir.resolve("repaired"));
            assertEquals(consumer ? List.of(3L,4L,5L) : List.of(2L,3L,4L), ids(orchestrator.recommend(req)));
            Files.writeString(dir.resolve(old ? "A.calls" : "B.calls"), Integer.toString(count.get()));
            Files.write(dir.resolve(old?"A.ids":"B.ids"),issued);
            return;
        }
        assertEquals(503,assertThrows(PublicHttpException.class,()->orchestrator.recommend(req)).getStatusCode().value());
        SeenRedis.add(redis,user,21L);
        var exposuresSeen=new HashSet<String>();
        try(var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            var results=new ArrayList<Future<RecommendResponse>>();
            for(int i=0;i<8;i++) results.add(pool.submit(()->orchestrator.recommend(req)));
            assertTrue(entered.await(10,TimeUnit.SECONDS));
            resume.countDown();
            for(var result:results) {
                var page=result.get(10,TimeUnit.SECONDS);
                assertEquals(List.of(1L,2L,3L),ids(page));
                for(var item:page.items()) assertTrue(exposuresSeen.add(item.exposureId()));
            }
        }
        assertEquals(24,exposuresSeen.size());assertEquals(1,count.get());
        verify(exposures,times(8)).log(eq(user),eq("feed"),anyString(),anyList());
        assertEquals(List.of(1L,2L,3L),ids(orchestrator.recommend(req)));
        assertEquals(1,count.get());
        SeenRedis.add(redis,user,1);
        long applied=System.nanoTime();
        assertEquals(List.of(2L,3L,4L),ids(orchestrator.recommend(req)));
        long replaced=System.nanoTime();
        assertEquals(2,count.get());
        SeenRedis.add(redis,user,1);
        assertEquals(List.of(2L,3L,4L),ids(orchestrator.recommend(req)));
        assertEquals(2,count.get());
        // 再切换到全看完的兼容兜底，不可泄漏旧页或卡死在等待槽。
        for(int i=2;i<=4;i++) SeenRedis.add(redis,user,i);
        assertEquals(3,orchestrator.recommend(req).items().size());
        redis.delete(com.recsys.common.constant.RedisKeys.seenGeneration(user));
        assertThrows(PublicHttpException.class,()->orchestrator.recommend(req));
        props.getCache().setStrictFreshness(false);
        assertEquals(3,orchestrator.recommend(req).items().size());
        System.out.println("FEEDBACK_CACHE concurrent=8 exposures=24 computations=1 changed_us="+(replaced-applied)/1000);
    }
    /** 每轮各 JVM 先准备八个请求，再同步放行，逐页核对物品顺序及交付编号。 */
    private static void concurrentPages(RecommendOrchestrator orchestrator,RecommendRequest req,Path dir,
                                        boolean old,String phase,List<Long> expected,List<String> issued) throws Exception {
        try(var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            var ready=new CountDownLatch(8);
            var start=new CountDownLatch(1);
            var requests=new ArrayList<Future<RecommendResponse>>();
            for(int i=0;i<8;i++) requests.add(pool.submit(()->{
                ready.countDown();
                assertTrue(start.await(10,TimeUnit.SECONDS));
                return orchestrator.recommend(req);
            }));
            assertTrue(ready.await(5,TimeUnit.SECONDS));
            Files.createFile(dir.resolve(phase+(old?"ReadyA":"ReadyB")));
            CandidateMultiInstanceIT.waitFor(dir.resolve(phase+(old?"ReadyB":"ReadyA")));
            start.countDown();
            for(var request:requests) {
                var page=request.get(10,TimeUnit.SECONDS);
                assertEquals(expected,ids(page));
                for(var item:page.items()) issued.add(Objects.requireNonNull(item.exposureId()));
            }
        }
    }

    private static List<Long> ids(RecommendResponse page) {
        return page.items().stream().map(RecommendItem::itemId).toList();
    }
}
