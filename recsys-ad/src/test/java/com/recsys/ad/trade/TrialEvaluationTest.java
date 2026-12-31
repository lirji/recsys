package com.recsys.ad.trade;

import com.recsys.ad.persistence.model.TrialRows.*;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Arrays;
import java.util.SplittableRandom;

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

    /** 以两层面积的闭式解复算每次整人抽样，避免用生产曲线逻辑验证自身。 */
    @Test void independentBootstrapIncludesTiesAndUnequalProbabilities() {
        var policy=new Policy("lab","v2","client",1,"visit","store","c".repeat(64),"d".repeat(64),
                1,100,1000,2500,5000,200,20,false,true,true);
        var users=new ArrayList<Unit>();
        for(int i=0;i<4000;i++) {
            boolean treated=i%4==0;
            boolean positive=treated?i%20<(i<2000?12:4):i%5==0;
            users.add(new Unit(treated,true,i<2000?200000:-100000,1100,positive,3,
                    treated?1:0,treated?1:0,treated?1:0,0,treated?100:0,0));
        }
        var report=TrialEvaluation.evaluate(policy,users,1200);
        assertEquals(List.of(),report.blockers());
        assertEquals(12000,report.opportunities());
        var result=report.estimates();
        var rng=new SplittableRandom(0x5245535953L);
        double[][] samples=new double[3][400];
        for(int b=-1;b<400;b++) {
            int high=0,top=0,total=0;
            for(int i=0;i<4000;i++) {
                int index=b<0?i:rng.nextInt(4000);
                Unit u=users.get(index);
                // 权重为 4 和 -4/3，以三倍整数精确累加。
                int impact=!u.result()?0:u.treatment()?12:-4;
                total+=impact;
                if(index<2000) {
                    high++;
                    top+=impact;
                }
            }
            double effect=total/12000d;
            double area=(top/12000d+(1-high/4000d)*effect)/2;
            if(b<0) {
                assertEquals(effect,result.effect().value(),1e-10);
                assertEquals(area,result.auuc().value(),1e-10);
                assertEquals(area-effect/2,result.qini().value(),1e-10);
                assertEquals(100/effect,result.incrementalCostMicros(),1e-8);
            } else {
                samples[0][b]=effect;
                samples[1][b]=area;
                samples[2][b]=area-effect/2;
            }
        }
        var intervals=List.of(result.effect(),result.auuc(),result.qini());
        for(int i=0;i<3;i++) {
            Arrays.sort(samples[i]);
            assertEquals(samples[i][9],intervals.get(i).lower(),1e-10);
            assertEquals(samples[i][389],intervals.get(i).upper(),1e-10);
        }
    }
}
