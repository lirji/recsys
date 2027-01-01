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
    /** 未获准的图仅在测试中直接加载，不能生成可供服务读取的清单。 */
    @Test void crossRuntime() throws Exception {
        var dir=Path.of(System.getProperty("objective.parity",System.getProperty("objective.dir")));
        if(!Files.exists(dir.resolve("parity.json"))) {
            assertEquals(1,new ObjectMapper().readTree(dir.resolve("objectives.json").toFile()).path("schema").asInt());
            return;
        }
        var inputs=new ObjectMapper().readTree(dir.resolve("parity.json").toFile());
        var env=ai.onnxruntime.OrtEnvironment.getEnvironment();
        var graph=dir.resolve(Files.exists(dir.resolve("diagnostic.onnx"))?"diagnostic.onnx":"objectives.onnx");
        try(var options=new ai.onnxruntime.OrtSession.SessionOptions()) {
            options.setIntraOpNumThreads(1);
            options.setInterOpNumThreads(1);
            try(var session=env.createSession(graph.toString(),options)) {
                var evidence=new ObjectMapper().readTree(dir.resolve("evaluation.json").toFile());
                int full=evidence.path("splits").path("test").asInt();
                for(String key:List.of("1","3","7",""+full,"probe")) {
                    boolean probe=key.equals("probe");
                    int n=probe?3:Integer.parseInt(key);
                    var batch=inputs.path(key);
                    float[][] x=probe?new float[][]{new float[5],{.25f,.5f,.75f,1,0},{1,1,1,1,1}}:
                            new ObjectMapper().treeToValue(batch.get("dense"),float[][].class);
                    var expected=probe?evidence.path("probe"):batch.get("expected");
                    assertEquals(n,x.length);
                    try(var in=ai.onnxruntime.OnnxTensor.createTensor(env,x);
                        var outputs=session.run(Map.of("dense",in))) {
                        var values=(float[][])outputs.get(0).getValue();
                        assertEquals(n,values.length);
                        double[] errors=new double[5];
                        for(int i=0;i<n;i++) {
                            assertEquals(5,values[i].length);
                            for(int j=0;j<5;j++) {
                                var score=expected.get(i).get(j);
                                assertTrue(score.isNumber());
                                errors[j]=Math.max(errors[j],Math.abs(values[i][j]-score.asDouble()));
                                assertTrue(errors[j]<2e-6);
                            }
                        }
                        System.out.println("OBJECTIVE JVM n="+key+" max="+Arrays.toString(errors));
                    }
                }
            }
        }
    }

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
        var mapper=new ObjectMapper();
        var header=temp.resolve("objectives.json");
        for(String failure:List.of("missing","reversed","version","selection")) {
            var altered=(com.fasterxml.jackson.databind.node.ObjectNode)manifest.deepCopy();
            var heads=(com.fasterxml.jackson.databind.node.ArrayNode)altered.path("heads");
            switch(failure) {
                case "missing" -> heads.remove(0);
                case "reversed" -> {
                    heads.removeAll();
                    heads.addAll((com.fasterxml.jackson.databind.node.ArrayNode)mapper.valueToTree(MultiObjectivePolicy.HEADS.reversed()));
                }
                case "version" -> altered.put("schema",manifest.path("schema").asInt()==1?2:1);
                case "selection" -> altered.put("selection","0".repeat(64));
            }
            byte[] bytes=mapper.writeValueAsBytes(altered);
            Files.write(header,bytes);
            assertThrows(Exception.class,()->ObjectiveModel.open(temp,ServingBundle.digest(bytes),scope,features,data));
        }
        Files.copy(source.resolve("objectives.json"),header,StandardCopyOption.REPLACE_EXISTING);
        Files.writeString(temp.resolve("objectives.onnx"),"changed",StandardOpenOption.APPEND);
        assertThrows(Exception.class,()->ObjectiveModel.open(temp,pin,scope,features,data));
    }
}
