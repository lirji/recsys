package com.recsys.ad.trade;

import com.recsys.ad.persistence.model.TrialRows.*;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class TrialEvaluationTest {
    private static Policy policy() {
        return new Policy("lab","v1","client",1,"visit","store","c".repeat(64),"d".repeat(64),
                1,100,1000,5000,5000,200,20,false,true,true);
    }
    private List<Unit> sample(boolean effect) {
        var rows=new ArrayList<Unit>();
        for(int group=0;group<2;group++) for(boolean treatment:List.of(false,true)) for(int n=0;n<400;n++) {
            int threshold=effect && treatment?(group==0?300:100):150;
            boolean hit=n<threshold;
            rows.add(new Unit(treatment,true,group==0?500000:-100000,1100,hit,3,
                    treatment?1:0,treatment?1:0,treatment?1:0,0,treatment?100:0,0));
        }
        // 训练用户不参与效果估计，多个入组机会不拆成多个独立用户。
        rows.add(new Unit(false,false,0,1000,true,10,0,0,0,0,0,0));
        return rows;
    }

    @Test void exactHeterogeneityTieHandlingAndNullEffect() {
        var r=TrialEvaluation.evaluate(policy(),sample(true),1200);
        assertEquals(1600,r.validation());
        assertEquals(4800,r.opportunities());
        assertEquals(800,r.visible());
        assertEquals(80000,r.costMicros());
        var e=r.estimates();
        assertEquals(.125,e.effect().value(),1e-12);
        assertEquals(.375,e.segments().get(0).effect(),1e-12);
        assertEquals(-.125,e.segments().get(1).effect(),1e-12);
        assertEquals(.125,e.auuc().value(),1e-12);
        assertEquals(.0625,e.qini().value(),1e-12);
        assertEquals(800,e.incrementalCostMicros(),1e-12);
        assertTrue(e.effect().lower()>0);
        assertEquals(r,TrialEvaluation.evaluate(policy(),sample(true),1200));
        var zero=TrialEvaluation.evaluate(policy(),sample(false),1200).estimates();
        assertEquals(0,zero.effect().value());
        assertEquals(0,zero.qini().value());
        assertTrue(zero.effect().lower()<0 && zero.effect().upper()>0);
        assertNull(zero.incrementalCostMicros());
    }

    @Test void unknownResultsUnsettledChargesAndAnyControlActivityWithholdEstimates() {
        var rows=sample(true);
        rows.set(1,new Unit(false,true,0,2000,null,1,1,1,0,0,0,1));
        var r=TrialEvaluation.evaluate(policy(),rows,1200);
        assertTrue(r.blockers().containsAll(List.of("UNSETTLED","CONTROL_ACTIVITY","MISSING_OUTCOME","IMMATURE")));
        assertNull(r.estimates());
        assertTrue(TrialEvaluation.evaluate(policy(),List.of(),1200).blockers().contains("NO_POSITIVE"));
        assertTrue(TrialEvaluation.evaluate(policy(),rows.subList(0,410),1200).blockers().contains("RATIO_MISMATCH"));
    }
}
