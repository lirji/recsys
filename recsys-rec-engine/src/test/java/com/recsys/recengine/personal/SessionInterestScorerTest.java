package com.recsys.recengine.personal;

import com.recsys.common.personal.PersonalSession;
import com.recsys.common.personal.PersonalSession.*;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.UUID;
import static com.recsys.common.personal.PersonalSession.*;
import static org.junit.jupiter.api.Assertions.*;

/** 两类兴趣切换和过期不会改变长期策略或突破单项约束。 */
class SessionInterestScorerTest {
    final long now=1_700_000_000_000L;
    final UUID id=UUID.randomUUID();
    Snapshot snapshot(List<Point> points) {
        return new Snapshot(VERSION,"ISOLATED",id,2,now-IDLE_MS,now+IDLE_MS,now-IDLE_MS+MAX_MS,true,points);
    }

    @Test void decaysByEventTimeAdaptsToNewCategoryAndBoundsContribution() {
        var old=new Point("1",PersonalSession.category("喜剧"),now-HALF_LIFE_MS,true,0,0);
        var fresh=new Point("2",PersonalSession.category("动作"),now,true,0,0);
        var first=SessionInterestScorer.from(snapshot(List.of(old)),now);
        assertEquals(1.025,first.apply(1,"喜剧"),1e-9);
        assertEquals(1,first.apply(1,"动作"));
        var turns=SessionInterestScorer.from(snapshot(List.of(fresh,old)),now);
        assertEquals(1.05,turns.apply(1,"动作"),1e-9);
        assertTrue(turns.apply(1,"动作")>turns.apply(1,"喜剧"));
        assertEquals(0,turns.apply(0,"喜剧"));
        var full=new Point("3",PersonalSession.category("动作"),now,true,60000,60000);
        var strong=SessionInterestScorer.from(snapshot(List.of(full,fresh)),now);
        assertEquals(1+MAX_GAIN,strong.apply(1,"动作"),1e-9);
        assertEquals(-1+MAX_GAIN,strong.apply(-1,"动作"),1e-9);
        assertEquals(1,strong.apply(1,null));
        assertEquals(1,SessionInterestScorer.from(snapshot(List.of(full)),now+IDLE_MS).apply(1,"动作"));
        assertThrows(IllegalArgumentException.class,()->snapshot(List.of(old,old)));
    }
}
