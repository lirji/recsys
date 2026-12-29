package com.recsys.rank;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MultiObjectivePolicyTest {
    @Test void convertsEachConditionalHeadToPerImpressionTerms() {
        var policy=new MultiObjectivePolicy(List.of(.4,.3,.2,.1),.1,.05,2);
        var s=policy.score(new MultiObjectivePolicy.Heads(.5,.8,.75,.4,.2),true,.5);
        assertEquals(.2,s.click(),1e-12);
        assertEquals(.09,s.watched(),1e-12);
        assertEquals(.032,s.completed(),1e-12);
        assertEquals(.01,s.favorite(),1e-12);
        assertEquals(.207,s.total(),1e-12);
        assertEquals(0,policy.score(new MultiObjectivePolicy.Heads(0,1,1,1,1),false,0).total());
        assertThrows(IllegalArgumentException.class,()->new MultiObjectivePolicy(List.of(.3,.3,.2,.1),0,0,2));
        assertThrows(IllegalArgumentException.class,()->new MultiObjectivePolicy.Heads(1,1,Double.NaN,1,0));
        assertThrows(IllegalArgumentException.class,()->new MultiObjectivePolicy.Heads(1,1,1,1,1.2));
        assertThrows(IllegalArgumentException.class,()->policy.score(new MultiObjectivePolicy.Heads(1,1,1,1,1),false,-1));
    }
}
