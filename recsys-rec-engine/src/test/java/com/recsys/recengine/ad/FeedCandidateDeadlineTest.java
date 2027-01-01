package com.recsys.recengine.ad;

import com.recsys.ad.AdDeadline;
import com.recsys.common.ad.delivery.SandboxDelivery.Query;
import com.recsys.common.query.StructuredQuery;
import com.recsys.proto.delivery.v1.CandidateReply;
import com.recsys.proto.delivery.v1.SandboxDeliveryServiceGrpc.SandboxDeliveryServiceBlockingStub;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 纯候选显式缩短 deadline，旧调用保留原 stub。 */
class FeedCandidateDeadlineTest {
    @Test void deadlineIsLocalToThisRead() {
        var original = mock(SandboxDeliveryServiceBlockingStub.class);
        var limited = mock(SandboxDeliveryServiceBlockingStub.class);
        var gateway = new GrpcAdServingGateway();
        ReflectionTestUtils.setField(gateway, "deliveryStub", original);
        var query = new Query(UUID.randomUUID(), "admin", 7, new StructuredQuery("x","x",null,null,null,null),
                1,"feed","b",.1);
        when(original.withDeadlineAfter(anyLong(), eq(TimeUnit.NANOSECONDS))).thenReturn(limited);
        when(limited.feedCandidates(any())).thenReturn(CandidateReply.getDefaultInstance());
        when(original.feedCandidates(any())).thenReturn(CandidateReply.getDefaultInstance());

        assertThrows(CompletionException.class, () -> gateway.sandboxFeedCandidates(query, AdDeadline.remaining(0)));
        verifyNoInteractions(original, limited);
        assertTrue(gateway.sandboxFeedCandidates(query, AdDeadline.remaining(TimeUnit.SECONDS.toNanos(2))).isEmpty());
        verify(original).withDeadlineAfter(eq(TimeUnit.MILLISECONDS.toNanos(800)), eq(TimeUnit.NANOSECONDS));
        verify(limited).feedCandidates(any());
        assertTrue(gateway.sandboxFeedCandidates(query).isEmpty());
        verify(original).feedCandidates(any());
        verifyNoMoreInteractions(original, limited);
    }
}
