package com.recsys.rank;

import com.recsys.common.rank.RankedItem;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** 显式调用，要求独立训练输出。不能因为缺件改为随机打分。 */
class ObjectiveModelIT {
    @Test void actualBundleAndMismatch(@TempDir Path temp) throws Exception {
        var source=Path.of(System.getProperty("objective.dir"));
        String pin=System.getProperty("objective.sha256");
        for(String name:List.of("objectives.json","objectives.onnx","evaluation.json")) Files.copy(source.resolve(name),temp.resolve(name));
        var manifest=new ObjectMapper().readTree(temp.resolve("objectives.json").toFile());
        String scope=manifest.get("scope").asText(),features=manifest.get("features").asText(),data=manifest.get("dataset").asText();
        assertThrows(Exception.class,()->ObjectiveModel.open(temp,pin,"other",features,data));
        assertThrows(Exception.class,()->ObjectiveModel.open(temp,pin,scope,features,"b".repeat(64)));
        assertThrows(Exception.class,()->ObjectiveModel.open(temp,pin,scope,"unknown",data));
        try(var model=ObjectiveModel.open(temp,pin,scope,features,data)) {
            var rows=new ArrayList<RankedItem>();
            for(int i=0;i<12;i++) {
                var m=new LinkedHashMap<String,Double>();
                for(String s:FeatureAssembler.FEATURE_ORDER) m.put(s,i/12d);
                rows.add(new RankedItem(i+1,.2,m));
            }
            var scores=model.predict(rows);
            assertEquals(12,scores.size());
            assertNotEquals(scores.get(2L),scores.get(9L));
            assertEquals(scores.get(8L),model.predict(List.of(rows.get(7))).get(8L));
            rows.add(new RankedItem(13,.3,Map.of()));
            assertThrows(IllegalArgumentException.class,()->model.predict(rows));
            System.out.printf("OBJECTIVE JVM rows=%d heads=%d%n",scores.size(),MultiObjectivePolicy.HEADS.size());
        }
        Files.writeString(temp.resolve("objectives.onnx"),"changed",StandardOpenOption.APPEND);
        assertThrows(Exception.class,()->ObjectiveModel.open(temp,pin,scope,features,data));
    }
}
