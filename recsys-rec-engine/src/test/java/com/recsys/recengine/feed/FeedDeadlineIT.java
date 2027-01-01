package com.recsys.recengine.feed;

import com.recsys.ad.AdProperties;
import com.recsys.common.ad.*;
import com.recsys.common.ad.delivery.SandboxDelivery.*;
import com.recsys.common.dto.*;
import com.recsys.common.exposure.*;
import com.recsys.common.query.*;
import com.recsys.content.Item;
import com.recsys.recengine.RecommendOrchestrator;
import com.recsys.recengine.ad.AdServingGateway;
import com.recsys.recengine.content.ContentGateway;
import com.recsys.recengine.experiment.ExperimentService;
import com.recsys.recengine.feed.FeedDelivery.*;
import org.junit.jupiter.api.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 只替换存储和远端。以真实混排、资格签名和恢复逻辑区分候选拒绝与准备未知。 */
class FeedDeadlineIT {
    final FeedDeliveryRepository repo=mock(FeedDeliveryRepository.class);
    final AdServingGateway ads=mock(AdServingGateway.class);
    final RecommendOrchestrator ranking=mock(RecommendOrchestrator.class);
    final Request req=new Request(UUID.randomUUID(),"admin",18,3,"feed","book");
    final NaturalQualificationToken keys=new NaturalQualificationToken("test",
            Map.of("test",Base64.getEncoder().encodeToString(new byte[32])));
    Operation current;
    FeedDeliveryService service;

    @BeforeEach void setUp() {
        var content=mock(ContentGateway.class);
        var parser=mock(QueryUnderstandingService.class);
        var settings=new Settings(true,List.of(2),1,"bucket",.1,NaturalQualification.TEXT_POLICY_V1);
        current=new Operation(req,settings,State.PREPARING,1,null);
        when(repo.find(req.operationId(),req.subject())).thenAnswer(call->Optional.of(current));
        when(repo.acquire(req.operationId(),req.subject())).thenAnswer(call->Optional.of(current));
        when(repo.databaseNow()).thenReturn(Instant.ofEpochMilli(1798800000000L));
        when(repo.freeze(any(),any())).thenAnswer(call->save(call.getArgument(1)));
        when(repo.progress(any(),any())).thenAnswer(call->save(call.getArgument(1)));
        when(parser.parse(anyString(),anyLong())).thenReturn(new StructuredQuery("book","book",null,null,null,null));
        var items=new ArrayList<RecommendItem>();
        var snapshots=new HashMap<Long,Item>();
        for(long id=1;id<=3;id++) {
            items.add(new RecommendItem(id,.5,List.of("seed"),"自然"));
            snapshots.put(id,new Item(id,"正文"+id,"类别",List.of(),"描述",.5));
        }
        when(content.findByIds(any())).thenReturn(snapshots);
        when(ranking.naturalCandidates(any())).thenReturn(new RecommendOrchestrator.NaturalCandidates(
                new RecommendResponse(req.userId(),req.scene(),items,"trace"),"natural"));
        service=new FeedDeliveryService(repo,ranking,content,parser,mock(ExperimentService.class),ads,
                new AdProperties(),keys,settings.policy(),false);
    }

    private boolean save(Plan plan) {
        current=new Operation(req,current.settings(),plan.complete()?State.COMPLETE:State.PREPARING,1,plan);
        return true;
    }

    private void naturalOnly(AdDisposition expected) {
        var op=service.deliver(req);
        assertEquals(expected,op.plan().adDisposition());
        assertEquals(State.COMPLETE,op.state());
        assertEquals(List.of(1L,2L,3L),op.plan().entries().stream().map(Entry::itemId).toList());
        for(var entry:op.plan().entries()) {
            var token=keys.verify(entry.natural().qualificationToken());
            assertEquals(entry.slot(),token.slot());
            assertEquals(req.operationId(),token.operationId());
        }
        assertEquals(op,service.deliver(req));
        verify(ads).sandboxFeedCandidates(any());
        verifyNoMoreInteractions(ads);
        verify(repo).relinquish(req.operationId(),1);
    }

    @Test void saturatedCandidatePoolPreservesNaturalOrder() {
        when(ads.sandboxFeedCandidates(any())).thenThrow(new RejectedExecutionException());
        naturalOnly(AdDisposition.CANDIDATES_UNAVAILABLE);
    }

    @Test void timeoutIsNotAnEligibleEmptyResult() {
        when(ads.sandboxFeedCandidates(any())).thenThrow(new CompletionException(new TimeoutException()));
        naturalOnly(AdDisposition.CANDIDATES_UNAVAILABLE);
    }

    @Test void actualEmptySetIsSeparate() {
        when(ads.sandboxFeedCandidates(any())).thenReturn(List.of());
        naturalOnly(AdDisposition.NO_ELIGIBLE_ADS);
    }

    @Test void naturalFailureCannotBeginPreparation() {
        when(ranking.naturalCandidates(any())).thenThrow(new IllegalStateException());
        assertThrows(IllegalStateException.class,()->service.deliver(req));
        verifyNoInteractions(ads);
        verify(repo).relinquish(req.operationId(),1);
    }

    @Test void unknownWriteAndUnknownLookupCannotCauseASecondWrite() {
        var child=UUID.randomUUID();
        var ad=new SponsoredAd(31,99,7,0,"标题",AdChannel.KW_EXACT,1,1,1,1,1,1,1,1,0,"CPM");
        var prepared=new Prepared(child,Status.QUALIFIED,"0.123456","qualified",Instant.ofEpochMilli(1798800300000L));
        when(ads.sandboxFeedCandidates(any())).thenReturn(List.of(new Candidate(child,ad,"offer")));
        when(ads.findSandboxPreparation(child,req.subject())).thenReturn(Optional.empty())
                .thenThrow(new CompletionException(new TimeoutException())).thenReturn(Optional.of(prepared));
        when(ads.prepareSandbox(any())).thenThrow(new CompletionException(new TimeoutException()));
        var frozen=service.deliver(req);
        assertEquals(State.PREPARING,frozen.state());
        assertEquals(List.of(1L,99L,2L),frozen.plan().entries().stream().map(Entry::itemId).toList());
        assertNull(frozen.plan().entries().get(1).preparation());
        assertEquals(frozen,service.find(req.operationId(),req.subject()).orElseThrow());
        assertEquals(frozen,service.deliver(req));
        var recovered=service.deliver(req);
        assertEquals(State.COMPLETE,recovered.state());
        assertEquals(prepared,recovered.plan().entries().get(1).preparation());
        for(int i:List.of(0,2)) assertEquals(frozen.plan().entries().get(i),recovered.plan().entries().get(i));
        verify(ads).prepareSandbox(new Prepare(req.operationId(),req.subject(),req.userId(),child,2,"offer"));
        verify(ads,times(3)).findSandboxPreparation(child,req.subject());
        verify(ads).sandboxFeedCandidates(any());
        verifyNoMoreInteractions(ads);
        verify(repo,times(3)).relinquish(req.operationId(),1);
    }
}
