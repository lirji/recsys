package com.recsys.recengine.feed;

import com.recsys.ad.AdDeadline;
import com.recsys.ad.AdProperties;
import org.junit.jupiter.api.Test;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/** 独占协调池的预算、上下文、拒绝、取消与排空反例，不启动投放或数据库。 */
class FeedCandidateCoordinatorTest {
    private AdProperties enabled() {
        var p = new AdProperties();
        p.getFeedCandidates().setEnabled(true);
        p.getFeedCandidates().setQueueMs(500);
        return p;
    }

    @Test void disabledAndInvalidConfiguration() {
        try (var pool = new FeedCandidateCoordinator(new AdProperties())) {
            assertNull(pool.start());
        }
        var p = enabled();
        p.getFeedCandidates().setPending(1);
        assertThrows(IllegalArgumentException.class, () -> new FeedCandidateCoordinator(p));
    }

    @Test void exhaustedBudgetDoesNotSubmitOrMerge() {
        try (var pool = new FeedCandidateCoordinator(enabled())) {
            var called = new AtomicBoolean();
            var expired = AdDeadline.remaining(0);
            var pending = pool.submit(7, expired, () -> called.compareAndSet(false, true));
            var ex = assertThrows(CompletionException.class, () -> pool.await(pending, pool.start()));
            assertEquals("timeout", FeedCandidateCoordinator.failure(ex));
            assertFalse(called.get());
            assertThrows(CompletionException.class, () -> pool.await(CompletableFuture.completedFuture(1), expired));
        }
    }

    @Test void inheritedDeadlineAndWorkerContext() {
        try (var pool = new FeedCandidateCoordinator(enabled())) {
            var parent = AdDeadline.remaining(TimeUnit.MILLISECONDS.toNanos(80));
            parent.call(() -> {
                assertEquals(0, pool.start().remainingNanos());
                return null;
            });
            var d = pool.start();
            var value = pool.submit(7, d, AdDeadline::current);
            assertSame(d, pool.await(value, d));
            assertNull(AdDeadline.current());
            var failed = pool.submit(8, d, () -> { throw new IllegalStateException(); });
            var ex = assertThrows(CompletionException.class, () -> pool.await(failed, d));
            assertEquals("unavailable", FeedCandidateCoordinator.failure(ex));
        }
    }

    @Test void cancellationCannotFreeUserOrWorkerUntilActualExit() throws Exception {
        var p = enabled();
        p.getFeedCandidates().setWorkers(2);
        var release = new CountDownLatch(1);
        var entered = new CountDownLatch(1);
        var exited = new CountDownLatch(2);
        try (var pool = new FeedCandidateCoordinator(p)) {
            var d = AdDeadline.remaining(TimeUnit.SECONDS.toNanos(5));
            java.util.function.Supplier<Integer> work = () -> {
                entered.countDown();
                try {
                    release.await(4, TimeUnit.SECONDS);
                    return 1;
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new CompletionException(ex);
                } finally {
                    exited.countDown();
                }
            };
            var one = pool.submit(1, d, work);
            assertTrue(entered.await(1, TimeUnit.SECONDS));
            var timeout = assertThrows(CompletionException.class,
                    () -> pool.await(one, AdDeadline.remaining(TimeUnit.MILLISECONDS.toNanos(10))));
            assertEquals("timeout", FeedCandidateCoordinator.failure(timeout));
            assertTrue(one.isCancelled());
            var same = pool.submit(1, d, work);
            assertEquals("rejected", FeedCandidateCoordinator.failure(
                    assertThrows(CompletionException.class, () -> pool.await(same, d))));
            var second = pool.submit(2, d, work);
            var full = pool.submit(3, d, work);
            assertEquals("rejected", FeedCandidateCoordinator.failure(
                    assertThrows(CompletionException.class, () -> pool.await(full, d))));
            release.countDown();
            assertEquals(1, pool.await(second, d));
            assertTrue(exited.await(1, TimeUnit.SECONDS));
            assertEquals(2, pool.await(pool.submit(1, d, () -> 2), d));
        } finally {
            release.countDown();
        }
    }

    @Test void interruptedWaitPreservesFlag() {
        try (var pool = new FeedCandidateCoordinator(enabled())) {
            var pending = new CompletableFuture<>();
            Thread.currentThread().interrupt();
            try {
                var ex = assertThrows(CompletionException.class, () -> pool.await(pending, pool.start()));
                assertEquals("cancelled", FeedCandidateCoordinator.failure(ex));
                assertTrue(Thread.currentThread().isInterrupted());
                assertTrue(pending.isCancelled());
            } finally {
                Thread.interrupted();
            }
        }
    }
}
