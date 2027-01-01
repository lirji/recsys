package com.recsys.recengine.feed;

import com.recsys.ad.AdDeadline;
import com.recsys.ad.AdProperties;
import com.recsys.common.dto.RecommendItem;
import com.recsys.common.dto.RecommendResponse;
import com.recsys.common.exposure.NaturalQualification;
import com.recsys.common.exposure.NaturalQualificationToken;
import com.recsys.common.query.QueryUnderstandingService;
import com.recsys.common.query.StructuredQuery;
import com.recsys.content.Item;
import com.recsys.recengine.RecommendOrchestrator;
import com.recsys.recengine.ad.AdServingGateway;
import com.recsys.recengine.content.ContentGateway;
import com.recsys.recengine.feed.FeedDelivery.*;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 双向栅栏证明纯候选与自然交错，超时后只能冻结自然结果。 */
class ParallelFeedPlanTest {
    @Test void lateReplyCannotAlterFrozenSlots() throws Exception {
        var p = new AdProperties();
        var cfg = p.getFeedCandidates();
        cfg.setEnabled(true);
        cfg.setQueueMs(500);
        var repo = mock(FeedDeliveryRepository.class);
        var ads = mock(AdServingGateway.class);
        var ranking = mock(RecommendOrchestrator.class);
        var parser = mock(QueryUnderstandingService.class);
        var content = mock(ContentGateway.class);
        var request = new Request(UUID.randomUUID(),"admin",18,2,"feed","book");
        var settings = new Settings(true,List.of(2),1,"bucket",.1,NaturalQualification.TEXT_POLICY_V1);
        var op = new Operation(request,settings,State.PREPARING,1,null);
        when(repo.find(any(),any())).thenReturn(Optional.of(op));
        when(repo.acquire(any(),any())).thenReturn(Optional.of(op));
        when(repo.databaseNow()).thenReturn(Instant.ofEpochMilli(1798800000000L));
        when(content.findByIds(any())).thenReturn(Map.of(1L,new Item(1,"正文","分类",List.of(),"描述",.5)));
        when(parser.parse(anyString(),anyLong())).thenReturn(new StructuredQuery("book","book",null,null,null,null));
        var keys = new NaturalQualificationToken("test",Map.of("test",Base64.getEncoder().encodeToString(new byte[32])));
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var exited = new CountDownLatch(1);
        var caller = Thread.currentThread();
        when(ads.sandboxFeedCandidates(any(),any())).thenAnswer(call -> {
            assertNotSame(caller,Thread.currentThread());
            assertSame(call.getArgument(1),AdDeadline.current());
            started.countDown();
            try {
                release.await(4,TimeUnit.SECONDS);
                return List.of();
            } finally {
                exited.countDown();
            }
        });
        when(ranking.naturalCandidates(any())).thenAnswer(call -> {
            assertSame(caller,Thread.currentThread());
            assertTrue(started.await(2,TimeUnit.SECONDS));
            var item = new RecommendItem(1,.5,List.of("seed"),"自然");
            return new RecommendOrchestrator.NaturalCandidates(new RecommendResponse(18,"feed",List.of(item),"trace"),"natural");
        });
        try (var pool = new FeedCandidateCoordinator(p)) {
            var service = new FeedDeliveryService(repo,ranking,content,parser,null,ads,p,keys,settings.policy(),true,pool);
            service.deliver(request);
            assertEquals(1,exited.getCount());
            var captured = ArgumentCaptor.forClass(Plan.class);
            verify(repo).freeze(eq(op),captured.capture());
            release.countDown();
            assertTrue(exited.await(1,TimeUnit.SECONDS));
            assertEquals(AdDisposition.CANDIDATES_UNAVAILABLE,captured.getValue().adDisposition());
            assertEquals(List.of(1L),captured.getValue().entries().stream().map(Entry::itemId).toList());
            verify(ads).sandboxFeedCandidates(any(),any());
            verifyNoMoreInteractions(ads);
        } finally {
            release.countDown();
        }
    }
}
