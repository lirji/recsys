package com.recsys.recengine.personal;

import com.recsys.common.personal.PersonalSession;
import com.recsys.common.personal.PersonalSession.*;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import java.util.Set;
import com.recsys.common.personal.Preferences;
import com.recsys.content.Item;
import com.recsys.recengine.rerank.RerankCandidate;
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

    /** 35 同一候选只改变事件时刻及设备兴趣，验证位置反转、半衰恢复和硬屏蔽。 */
    @Test void rankingMovesOnlyWithinEligibleItemsAndExpires() {
        var rule=new Preferences.Rule(id,Preferences.Kind.BLOCK_ITEM,"3",0,null,1);
        var prefs=new Preferences.Snapshot(1,1,true,true,true,List.of(rule));
        var items=Map.of(1L,new Item(1,"甲","喜剧",List.of(),"",1),
                2L,new Item(2,"乙","动作",List.of(),"",1),
                3L,new Item(3,"丙","喜剧",List.of(),"",1));
        var candidates=List.of(new RerankCandidate(1,.8),new RerankCandidate(2,.83),new RerankCandidate(3,10));
        var a=snapshot(List.of(new Point("1",PersonalSession.category("喜剧"),now,true,0,0)));
        var b=snapshot(List.of(new Point("2",PersonalSession.category("动作"),now,true,0,0)));
        for(long offset:List.of(0L,120000L,IDLE_MS)) {
            var ranked=new PersonalRanking(prefs,Set::copyOf,SessionInterestScorer.from(a,now+offset));
            assertEquals(Set.of(1L,2L),ranked.eligible(List.of(1L,2L,3L)));
            var result=ranked.apply(candidates,items);
            assertEquals(2,result.size());
            assertEquals(offset==0?1L:2L,result.getFirst().itemId());
            assertEquals(offset==0?.84:offset==120000?.82:.8,
                    result.stream().filter(r->r.itemId()==1).findFirst().orElseThrow().score(),1e-9);
        }
        var second=new PersonalRanking(prefs,Set::copyOf,SessionInterestScorer.from(b,now));
        var actual=second.apply(candidates,items);
        assertEquals(2L,actual.getFirst().itemId());
        assertEquals(.83*1.05,actual.getFirst().score(),1e-9);
        assertEquals(.8,actual.getLast().score(),1e-9);
        assertEquals(new PersonalRanking(prefs,Set::copyOf).apply(candidates,items),
                new PersonalRanking(prefs,Set::copyOf,SessionInterestScorer.from(null,now)).apply(candidates,items));
    }
}
