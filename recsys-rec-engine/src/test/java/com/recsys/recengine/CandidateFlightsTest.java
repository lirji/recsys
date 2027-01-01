package com.recsys.recengine;

import com.recsys.common.dto.RecommendItem;
import com.recsys.platform.web.PublicHttpException;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

/** 占位有界、等待取消不打断首个调用、交付身份不可共享。 */
class CandidateFlightsTest {
    final CandidateFlights flights=new CandidateFlights(1,2);
    final RecCache.Scope scope=new RecCache.Scope(7,"feed",1,null,"generation");
    final RecCache.CacheEntry page=new RecCache.CacheEntry(List.of(new RecommendItem(1,.8,List.of("HOT"),"ok")),"test");

    @Test void boundsWaitersAndDoesNotShareDeliveryIds() {
        try(var leader=flights.enter(scope);var next=flights.enter(scope);var third=flights.enter(scope)) {
            assertTrue(leader.leader());assertFalse(next.leader());
            assertThrows(PublicHttpException.class,()->flights.enter(scope));
            assertThrows(PublicHttpException.class,()->flights.enter(new RecCache.Scope(20,"feed",1,null)));
            assertThrows(PublicHttpException.class,()->next.await(15));
            assertThrows(IllegalStateException.class,()->leader.complete(
                    new RecCache.CacheEntry(List.of(page.items().getFirst().withExposureId("already")),"test")));
            leader.complete(page);
            assertEquals(page,third.await(50));
        }
        try(var fresh=flights.enter(scope)) { assertTrue(fresh.leader()); }
    }
    /** 同用户通过切换场景、反馈代制造不同键，不能耗尽所有人的回源名额。 */
    @Test void invalidationStormLeavesRoomForColdUsers() {
        var shared = new CandidateFlights(4, 2);
        try (var first = shared.enter(scope);
             var second = shared.enter(new RecCache.Scope(7, "feed", 1, null, "next"));
             var waiter = shared.enter(scope)) {
            assertTrue(first.leader());
            assertTrue(second.leader());
            assertFalse(waiter.leader());
            assertThrows(PublicHttpException.class, () -> shared.enter(new RecCache.Scope(7, "other", 1, null)));
            for (int i = 0; i < 100; i++) {
                try (var cold = shared.enter(new RecCache.Scope(1000 + i, "feed", 1, null))) {
                    assertTrue(cold.leader());
                }
            }
        }
        try (var retry = shared.enter(scope)) {
            assertTrue(retry.leader());
        }
    }

    @Test void leaderFailureReleasesAllSlots() {
        var first=flights.enter(scope);
        try(var waiter=flights.enter(scope)) {
            first.close();
            assertThrows(PublicHttpException.class,()->waiter.await(50));
            first.close();
            try(var retry=flights.enter(scope)) {
                assertTrue(retry.leader());
                assertThrows(PublicHttpException.class,()->flights.enter(new RecCache.Scope(1,"other",1,null)));
            }
        }
    }
}
