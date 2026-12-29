package com.recsys.ad;

import com.recsys.common.ad.*;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.List;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AdLaneTest {
    @Test void lateUserQueryDoesNotBlockHotOrReleaseItsSlot() throws Exception {
        var repo = mock(AdRepository.class);
        var config = new AdProperties();
        config.getRecall().setTimeoutMs(300);
        var service = new JdbcAdRecallService(repo, mock(StringRedisTemplate.class), config);
        var release = new CountDownLatch(1);
        var hot = new AdCandidate(1, 2, 3, 0, 1, AdChannel.HOT_AD, 1, 1);
        when(repo.hot(anyInt())).thenReturn(List.of(hot));
        when(repo.u2a(eq(1L), anyInt())).thenAnswer(call -> {
            release.await(8, TimeUnit.SECONDS);
            return List.of();
        });
        var request = new AdRecallContext(null, 1, 10, List.of());
        try {
            assertTimeout(java.time.Duration.ofSeconds(3), () -> {
                assertEquals(List.of(hot), service.recall(request));
                assertEquals(List.of(hot), service.recall(request));
            });
            verify(repo, times(1)).u2a(eq(1L), anyInt());
        } finally {
            release.countDown();
            service.shutdown();
        }
        assertTrue(service.recall(request).isEmpty());
    }

    @Test void rejectBeforeDispatchAndDrainExistingWork() throws Exception {
        var release = new CountDownLatch(1);
        var lane = new AdLane("test", 1, 0);
        try {
            var result = lane.submit(1, () -> {
                try { return release.await(5, TimeUnit.SECONDS); }
                catch (InterruptedException e) { return false; }
            });
            assertThrows(RejectedExecutionException.class, () -> lane.submit(1, () -> true));
            assertThrows(RejectedExecutionException.class, () -> lane.submit(2, () -> true));
            lane.close();
            release.countDown();
            assertTrue(result.get(2, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            lane.close();
        }
    }
}
