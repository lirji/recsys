package com.recsys.recall.execution;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import java.util.concurrent.*;
import static com.recsys.recall.execution.SearchExecution.*;
import static org.junit.jupiter.api.Assertions.*;

class SearchExecutionTest {
    private static long later() { return System.nanoTime()+TimeUnit.SECONDS.toNanos(5); }

    @Test void cancellationDoesNotFreeRealWorkerOtherRouteCanFinish() throws Exception {
        var meters=new SimpleMeterRegistry();
        var start=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        try(var pool=new SearchExecution(meters)) {
            var work=pool.submit(Route.RERANK,later(),()->{
                start.countDown();
                while(release.getCount()!=0) {
                    try { if(!release.await(5,TimeUnit.SECONDS)) throw new TimeoutException(); }
                    catch(InterruptedException ignored) { }
                }
                return 1;
            });
            try {
                assertTrue(start.await(3,TimeUnit.SECONDS));
                work.close();
                assertFalse(work.await().usable());
                assertEquals(Status.REJECTED,pool.submit(Route.RERANK,later(),()->0).await().status());
                assertEquals(9,pool.submit(Route.LEXICAL,later(),()->9).await().value());
                assertEquals(Status.TIMEOUT,pool.submit(Route.SEMANTIC,0,()->false).await().status());
                assertEquals(Status.OFF,pool.submit(Route.VISUAL,later(),null).await().status());
                assertEquals(Status.FAILED,pool.submit(Route.SUGGEST,later(),()->{throw new IllegalStateException();}).await().status());
            } finally { release.countDown(); }
        } finally { meters.close(); }
    }

    @Test void deadlineIncludesTimeInModelAndReportsOutcomeOnce() {
        var meters=new SimpleMeterRegistry();
        try(var pool=new SearchExecution(meters)) {
            var slow=pool.submit(Route.LEXICAL,System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(100),()->{
                Thread.sleep(1500);return true;
            });
            assertEquals(Status.TIMEOUT,slow.await().status());
            assertNull(slow.await().value());
            assertEquals(1,meters.get("recsys.search.attempt").counter().count());
        } finally { meters.close(); }
    }
}
