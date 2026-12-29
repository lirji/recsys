package com.recsys.recengine;

import com.recsys.common.content.ItemCatalogReader;
import com.recsys.recall.RecallProperties;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.health.Status;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 空库、依赖异常和超时必须有独立结果，只有显式要求目录时才阻断接流。 */
class ColdCatalogInitializationTest {
    private final ItemCatalogReader catalog = mock(ItemCatalogReader.class);

    @Test void disabledByDefault() {
        var probe = new ColdCatalogInitialization(catalog, new RecallProperties(), false, false);
        probe.afterSingletonsInstantiated();
        assertEquals(Status.UP, probe.health().getStatus());
        verifyNoInteractions(catalog);
    }

    @Test void optionalEmptyIsHealthy() {
        var probe = new ColdCatalogInitialization(catalog, new RecallProperties(), true, false);
        probe.afterSingletonsInstantiated();
        assertEquals("EMPTY", probe.health().getDetails().get("catalog"));
        assertEquals(Status.UP, probe.health().getStatus());
        verify(catalog).coldStartByCategory(anyInt(), anyInt());
        verifyNoMoreInteractions(catalog);
    }

    @Test void dependencyFailureThenRecovery() {
        var probe = new ColdCatalogInitialization(catalog, new RecallProperties(), false, true);
        when(catalog.coldStartByCategory(anyInt(), anyInt()))
                .thenThrow(new IllegalStateException("private"))
                .thenReturn(List.of(new ItemCatalogReader.ColdItem(1, "a", 1, 1)));
        assertEquals(Status.OUT_OF_SERVICE, probe.health().getStatus());
        probe.afterSingletonsInstantiated();
        assertEquals("UNAVAILABLE", probe.health().getDetails().get("catalog"));
        assertEquals(Status.OUT_OF_SERVICE, probe.health().getStatus());
        verify(catalog).coldStartByCategory(anyInt(), anyInt());
        // 推进重试窗口，多次探测仅允许一个恢复读取。
        org.springframework.test.util.ReflectionTestUtils.setField(probe, "lastAttempt",
                System.nanoTime() - TimeUnit.SECONDS.toNanos(31));
        java.util.stream.IntStream.range(0, 12).parallel().forEach(i -> probe.health());
        org.awaitility.Awaitility.await().untilAsserted(() ->
                assertEquals(Status.UP, probe.health().getStatus()));
        verify(catalog, times(2)).coldStartByCategory(anyInt(), anyInt());
    }

    @Test void requiredEmptyBlocksTraffic() {
        var probe = new ColdCatalogInitialization(catalog, new RecallProperties(), false, true);
        probe.afterSingletonsInstantiated();
        assertEquals("EMPTY", probe.health().getDetails().get("catalog"));
        assertEquals(Status.OUT_OF_SERVICE, probe.health().getStatus());
    }

    @Test void cancelSlowRead() throws Exception {
        var probe = new ColdCatalogInitialization(catalog, new RecallProperties(), true, true);
        var finished = new CountDownLatch(1);
        when(catalog.coldStartByCategory(anyInt(), anyInt())).thenAnswer(call -> {
            try {
                Thread.sleep(10000);
            } finally {
                finished.countDown();
            }
            return List.of();
        });
        probe.initialize(500);
        assertTrue(finished.await(2, TimeUnit.SECONDS));
        assertEquals("TIMEOUT", probe.health().getDetails().get("catalog"));
        assertEquals(Status.OUT_OF_SERVICE, probe.health().getStatus());
    }
}
