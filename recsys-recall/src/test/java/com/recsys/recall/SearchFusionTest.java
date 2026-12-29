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
}
