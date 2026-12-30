package com.recsys.recall;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SearchFusionTest {
    static final SearchFusion.Policy P=new SearchFusion.Policy(60,1,1,.5,3,2);
    @Test void missingSourcesDuplicatesTiesAndDifferentWeights() {
        var out=SearchFusion.combine(P,List.of(9L,9L,8L,6L,4L),List.of(8L,9L,7L),List.of(1L));
        assertEquals(List.of(8L,9L,6L,7L,1L),out.stream().map(SearchFusion.Candidate::itemId).toList());
        assertEquals(List.of("LEXICAL","SEMANTIC"),out.getFirst().sources());
        assertEquals(1.0/61+1.0/62,out.getFirst().score(),1e-12);
        assertEquals(.5/61,out.getLast().score(),1e-12);
        assertEquals(2,out.getFirst().lexicalRank());
        assertEquals(4,SearchFusion.combine(new SearchFusion.Policy(5,1,0,0,1,0),
                List.of(4L,7L),List.of(7L),List.of(8L)).getFirst().itemId());
        assertThrows(IllegalArgumentException.class,()->new SearchFusion.Policy(1,Double.NaN,1,0,10,5));
        assertThrows(IllegalArgumentException.class,()->new SearchFusion.Policy(1,0,0,0,10,5));
        assertThrows(IllegalArgumentException.class,()->SearchFusion.combine(P,List.of(-1L),List.of(),List.of()));
    }
    @Test void boundedHeadOnlyStableFallbackAndScoreValidation() {
        var before=SearchFusion.combine(P,List.of(9L,8L,7L),List.of(),List.of());
        var after=SearchFusion.rerank(before,2,List.of(.5,.9));
        assertEquals(List.of(8L,9L,7L),after.stream().map(SearchFusion.Candidate::itemId).toList());
        assertEquals(before,SearchFusion.rerank(before,2,List.of(.5,.5)));
        assertEquals(before,SearchFusion.rerank(before,2,List.of(.1,.99),java.util.Set.of(9L)));
        assertEquals(before.getLast(),after.getLast());
        assertThrows(IllegalArgumentException.class,()->SearchFusion.rerank(before,2,List.of(.5)));
        assertThrows(IllegalArgumentException.class,()->SearchFusion.rerank(before,2,List.of(.5,Double.NaN)));
    }

    /** 用三路原始列表独立复算生产权重，验证限额在去重后生效，精排不触碰尾段。 */
    @Test void fullWidthFusionAndProtectedHead() {
        var policy=new SearchFusion.Policy(60,1,.8,1,100,32);
        var lexical=new java.util.ArrayList<Long>();
        var semantic=new java.util.ArrayList<Long>();
        var visual=new java.util.ArrayList<Long>();
        for(long i=1;i<=120;i++) {
            lexical.add(i);
            lexical.add(i);
            semantic.add(151-i);
            visual.add(i+80);
        }
        var rows=SearchFusion.combine(policy,lexical,semantic,visual);
        var scores=new java.util.HashMap<Long,Double>();
        for(long id=1;id<=180;id++) {
            double expected=(id<=100?1d/(60+id):0)+(id>=51 && id<=150?.8/(211-id):0)
                    +(id>=81?1d/(id-20):0);
            scores.put(id,expected);
        }
        var order=scores.keySet().stream().sorted(java.util.Comparator
                .<Long>comparingDouble(scores::get).reversed().thenComparingLong(Long::longValue)).toList();
        assertEquals(order,rows.stream().map(SearchFusion.Candidate::itemId).toList());
        rows.forEach(row->assertEquals(scores.get(row.itemId()),row.score(),1e-12));
        var sorted=SearchFusion.rerank(rows,32,java.util.stream.IntStream.range(0,32)
                .mapToObj(i->i/32d).toList(),java.util.Set.of(order.get(0)));
        assertEquals(rows.getFirst(),sorted.getFirst());
        assertEquals(rows.subList(1,32).reversed(),sorted.subList(1,32));
        assertEquals(rows.subList(32,180),sorted.subList(32,180));
    }
}
