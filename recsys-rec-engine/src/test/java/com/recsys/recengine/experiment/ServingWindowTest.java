package com.recsys.recengine.experiment;

import com.recsys.common.rank.RankedItem;
import com.recsys.common.recall.*;
import com.recsys.rank.RankRouter;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static com.recsys.common.recall.RecallChannel.*;
import static org.junit.jupiter.api.Assertions.*;

class ServingWindowTest {
    @Test void lateEmptyAndDuplicateContributionsAreDifferentAndMixedModelDoesNotPass() {
        var window=new ServingWindow("v1",Clock.fixed(Instant.ofEpochSecond(6000),ZoneOffset.UTC));
        var explain=new RecallExplain();
        explain.complete(HOT,2,true);
        explain.complete(I2I,1,true);
        explain.complete(TAG,0,true);
        explain.complete(GRAPH,0,false);
        window.recall(explain,List.of(new RecallItem(1,1.,I2I,List.of(I2I,HOT)),new RecallItem(2,.5,HOT)));
        var result=List.of(new RankedItem(1,.5,Map.of()));
        window.rank(new RankRouter.Decision(result,"onnx","rule","not_ready",null));
        window.rank(new RankRouter.Decision(result,"v1","rule","ok",null));
        window.rank(new RankRouter.Decision(result,"onnx","onnx","ok","v1"));
        var s=window.snapshot("test","a","v1",2,1,6001);
        assertEquals(2,s.requested());
        assertEquals(1,s.adopted());
        assertEquals(1,s.fallback());
        assertEquals(1,s.lanes().get("HOT").unique());
        assertEquals(0,s.lanes().get("I2I").unique());
        assertEquals(1,s.lanes().get("TAG").onTime());
        assertEquals(0,s.lanes().get("GRAPH").onTime());
        window.rank(new RankRouter.Decision(result,"onnx","onnx","ok","different"));
        assertEquals(0,window.snapshot("test","a","v1",2,2,6002).adopted());
        assertEquals(0,window.snapshot("test","a","v1",2,2,6300).requested());
    }
}
