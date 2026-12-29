package com.recsys.recengine;

import com.recsys.common.recall.RecallChannel;
import com.recsys.recall.channel.ColdStartRecaller;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 预读不依赖真实用户，不重试空目录且超时后向独占工作线程发出取消信号。 */
class ColdCatalogInitializationTest {
    @Test void readOnlyOnce() {
        var cold = mock(ColdStartRecaller.class);
        when(cold.recall(any())).thenReturn(List.of());
        new ColdCatalogInitialization(cold).afterSingletonsInstantiated();
        verify(cold).recall(argThat(ctx -> ctx.userId() == 0
                && ctx.enabledChannels().equals(List.of(RecallChannel.COLD))));
        verifyNoMoreInteractions(cold);
    }

    @Test void cancelSlowRead() throws Exception {
        var cold = mock(ColdStartRecaller.class);
        var finished = new CountDownLatch(1);
        when(cold.recall(any())).thenAnswer(call -> {
            try {
                Thread.sleep(10000);
            } finally {
                finished.countDown();
            }
            return List.of();
        });
        new ColdCatalogInitialization(cold).initialize(500);
        assertTrue(finished.await(2, TimeUnit.SECONDS));
        verify(cold).recall(any());
    }
}
