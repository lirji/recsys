package com.recsys.rank;

import ai.onnxruntime.*;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.common.constant.FeatureRelease;
import com.recsys.common.rank.RankedItem;
import com.recsys.rank.MultiObjectivePolicy.Heads;
import java.nio.file.*;
import java.util.*;

/** 隔离五目标模型。固定清单、五维输入和五列条件输出，缺任一行或任意分量时整批失效。 */
public final class ObjectiveModel implements AutoCloseable {
    private static final ObjectMapper JSON=new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES,
                    DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(com.fasterxml.jackson.databind.MapperFeature.ALLOW_COERCION_OF_SCALARS);
    private record Manifest(int schema,String scope,String dataset,String source,String features,String observations,
                            String targets,String samples,String model,String report,List<String> order,List<String> heads,
                            String calibration,List<Double> weights,double repeatPenalty,double fatiguePenalty,
                            int categoryLimit,String scene) {}
    private final OrtSession session;
    private final MultiObjectivePolicy policy;

    private ObjectiveModel(OrtSession session,MultiObjectivePolicy policy) {
        this.session=session;
        this.policy=policy;
    }

    /** 试验只接受隔离来源，加载前交叉比对实际特征发布与数据集。 */
    public static ObjectiveModel open(Path dir,String sha,String scope,String featureVersion,String dataset) throws Exception {
        require(dir.isAbsolute() && dir.normalize().equals(dir) && Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS));
        var m=JSON.readValue(ServingBundle.read(dir.resolve("objectives.json"),sha,65536),Manifest.class);
        require(m.schema==1 && "SANDBOX".equals(m.source) && "feed".equals(m.scene)
                && scope.equals(m.scope) && scope.equals(FeatureRelease.parse(featureVersion).scope())
                && featureVersion.equals(m.features) && dataset.equals(m.dataset)
                && FeatureAssembler.FEATURE_ORDER.equals(m.order) && MultiObjectivePolicy.HEADS.equals(m.heads)
                && MultiObjectivePolicy.CALIBRATION.equals(m.calibration));
        for(String pin:List.of(m.dataset,m.observations,m.targets,m.samples,m.model,m.report)) require(pin.matches("[0-9a-f]{64}"));
        var policy=new MultiObjectivePolicy(m.weights,m.repeatPenalty,m.fatiguePenalty,m.categoryLimit);
        var evidence=JSON.readTree(ServingBundle.read(dir.resolve("evaluation.json"),m.report,262144));
        require("DIAGNOSTIC_ONLY".equals(evidence.path("state").textValue()));
        for(String h:m.heads) {
            var result=evidence.path("groups").path("all").path(h).path("calibrated");
            require(result.path("n").isIntegralNumber() && result.get("n").asLong()>=10
                    && result.path("brier").isNumber() && result.path("ece").isNumber());
        }
        byte[] bytes=ServingBundle.read(dir.resolve("objectives.onnx"),m.model,16*1024*1024);
        OrtSession session;
        try(var options=new OrtSession.SessionOptions()) {
            options.setIntraOpNumThreads(1);
            options.setInterOpNumThreads(1);
            session=OrtEnvironment.getEnvironment().createSession(bytes,options);
        }
        try {
            check(session.getInputInfo(),"dense");
            check(session.getOutputInfo(),"conditional");
            var loaded=new ObjectiveModel(session,policy);
            loaded.run(new float[1][5]);
            var probe=loaded.run(new float[][]{new float[5],{.25f,.5f,.75f,1,0},{1,1,1,1,1}});
            var expected=evidence.path("probe");
            require(expected.isArray() && expected.size()==probe.size());
            for(int i=0;i<probe.size();i++) {
                var h=probe.get(i);
                var values=new double[]{h.click(),h.play(),h.watched(),h.completed(),h.favorite()};
                require(expected.get(i).isArray() && expected.get(i).size()==5);
                for(int j=0;j<5;j++) {
                    var value=expected.get(i).get(j);
                    require(value.isNumber() && Math.abs(value.asDouble()-values[j])<2e-6);
                }
            }
            return loaded;
        } catch(Exception failure) {
            session.close();
            throw failure;
        }
    }

    private static void check(Map<String,NodeInfo> tensors,String name) {
        require(tensors.keySet().equals(Set.of(name)) && tensors.get(name).getInfo() instanceof TensorInfo t
                && t.type==OnnxJavaType.FLOAT && t.getShape().length==2 && t.getShape()[0]<0 && t.getShape()[1]==5);
    }

    /** 权重、疲劳与同类上限只能整体替换。 */
    public MultiObjectivePolicy policy() { return policy; }

    /** 使用基线排序的同一批决策时特征。缺失值不能用默认零填充。 */
    public Map<Long,Heads> predict(List<RankedItem> rows) throws OrtException {
        require(!rows.isEmpty() && rows.size()<=1000);
        var x=new float[rows.size()][5];
        var ids=new LinkedHashSet<Long>();
        for(int r=0;r<rows.size();r++) {
            var row=rows.get(r);
            require(row.itemId()>0 && ids.add(row.itemId()) && row.featureSnapshot()!=null);
            for(int j=0;j<5;j++) {
                var value=row.featureSnapshot().get(FeatureAssembler.FEATURE_ORDER.get(j));
                require(value!=null && value>=0 && value<=1);
                x[r][j]=value.floatValue();
            }
        }
        var result=run(x);
        var mapped=new LinkedHashMap<Long,Heads>();
        int index=0;
        for(long id:ids) mapped.put(id,result.get(index++));
        return Map.copyOf(mapped);
    }

    private List<Heads> run(float[][] x) throws OrtException {
        try(var in=OnnxTensor.createTensor(OrtEnvironment.getEnvironment(),x);
            var result=session.run(Map.of("dense",in))) {
            var outputs=(float[][]) result.get(0).getValue();
            require(outputs.length==x.length);
            var out=new ArrayList<Heads>();
            for(float[] h:outputs) {
                require(h.length==5);
                out.add(new Heads(h[0],h[1],h[2],h[3],h[4]));
            }
            return List.copyOf(out);
        }
    }

    private static void require(boolean ok) {
        if(!ok) throw new IllegalArgumentException("多目标模型契约不符");
    }

    /** 停用后释放原生会话。 */
    @Override public void close() throws OrtException { session.close(); }
}
