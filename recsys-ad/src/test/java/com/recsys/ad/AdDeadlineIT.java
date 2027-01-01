package com.recsys.ad;

import org.junit.jupiter.api.Test;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.junit.jupiter.api.Assertions.*;

/** 截止、预留与父调用传播均以单调钟验证，不依赖机器调度精度。 */
class AdDeadlineIT {
    @Test void oneBudgetAcrossQueueConnectionAndSql() {
        var settings=new AdProperties().getFeedCandidates();
        assertFalse(settings.isEnabled());
        var clock=new AtomicLong();
        var budget=AdDeadline.start(settings,Long.MAX_VALUE,clock::get);
        clock.addAndGet(MILLISECONDS.toNanos(120));
        assertEquals(MILLISECONDS.toNanos(380),budget.remainingNanos());
        clock.addAndGet(MILLISECONDS.toNanos(60));
        assertEquals(MILLISECONDS.toNanos(320),budget.remainingNanos());
        assertEquals(MILLISECONDS.toNanos(40),budget.remainingNanos(40));
        assertEquals(MILLISECONDS.toNanos(70),AdDeadline.start(settings,MILLISECONDS.toNanos(170),clock::get).remainingNanos());
        assertEquals(0,AdDeadline.start(settings,Long.MIN_VALUE,clock::get).remainingNanos());
    }

    @Test void nestedCallCannotExtendAndDropsLateResult() {
        var clock=new AtomicLong();
        var budget=AdDeadline.start(new AdProperties().getFeedCandidates(),100000001,clock::get);
        var late=assertThrows(CompletionException.class,()->budget.call(()->AdDeadline.remaining(Long.MAX_VALUE).call(()->{
            assertSame(budget,AdDeadline.current());
            return clock.incrementAndGet();
        })));
        assertInstanceOf(TimeoutException.class,late.getCause());
        assertNull(AdDeadline.current());
        assertThrows(CompletionException.class,()->budget.call(()->fail("截止后不得提交")));
    }
}
