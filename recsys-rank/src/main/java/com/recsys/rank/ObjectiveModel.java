package com.recsys.rank;

import ai.onnxruntime.*;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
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
                            int categoryLimit,String scene,String policy,String selection) {}
    private final OrtSession session;
    private final MultiObjectivePolicy policy;

    private ObjectiveModel(OrtSession session,MultiObjectivePolicy policy) {
        this.session=session;
        this.policy=policy;
    }

    /** 试验只接受隔离来源，加载前交叉比对实际特征发布与数据集。 */
    public static ObjectiveModel open(Path dir,String sha,String scope,String featureVersion,String dataset) throws Exception {
        require(dir.isAbsolute() && dir.normalize().equals(dir) && Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS));
        var header=JSON.readValue(ServingBundle.read(dir.resolve("objectives.json"),sha,65536),
                com.fasterxml.jackson.databind.node.ObjectNode.class);
        if(header.path("schema").asInt()==1) {
            require(!header.has("policy") && !header.has("selection"));
            header.putNull("policy").putNull("selection");
        }
        var m=JSON.treeToValue(header,Manifest.class);
        require((m.schema==1 || m.schema==2) && "SANDBOX".equals(m.source) && "feed".equals(m.scene)
                && scope.equals(m.scope) && scope.equals(FeatureRelease.parse(featureVersion).scope())
                && featureVersion.equals(m.features) && dataset.equals(m.dataset)
                && FeatureAssembler.FEATURE_ORDER.equals(m.order) && MultiObjectivePolicy.HEADS.equals(m.heads)
                && (m.schema==1?MultiObjectivePolicy.CALIBRATION:MultiObjectivePolicy.CALIBRATION_V2).equals(m.calibration));
        for(String pin:List.of(m.dataset,m.observations,m.targets,m.samples,m.model,m.report)) require(pin.matches("[0-9a-f]{64}"));
        var policy=new MultiObjectivePolicy(m.weights,m.repeatPenalty,m.fatiguePenalty,m.categoryLimit);
        var evidence=JSON.readTree(ServingBundle.read(dir.resolve("evaluation.json"),m.report,262144));
        require("DIAGNOSTIC_ONLY".equals(evidence.path("state").textValue()));
        if(m.schema==2) validateSelection(m,evidence);
        else {
            require(!evidence.has("selection") && !evidence.has("schema"));
            for(String h:m.heads) {
                var result=evidence.path("groups").path("all").path(h).path("calibrated");
                require(result.path("n").isIntegralNumber() && result.get("n").asLong()>=10
                        && result.path("brier").isNumber() && result.path("ece").isNumber());
            }
        }
        byte[] bytes=ServingBundle.read(dir.resolve("objectives.onnx"),m.model,16*1024*1024);
        OrtSession session;
        try(var options=new OrtSession.SessionOptions()) {
            options.setIntraOpNumThreads(1);
            options.setInterOpNumThreads(1);
            session=OrtEnvironment.getEnvironment().createSession(bytes,options);
        }
        try {
            var metadata=session.getMetadata().getCustomMetadata();
            if(m.schema==2) require(metadata.equals(Map.of("calibration",m.calibration,"selection",m.selection,"policy",m.policy)));
            else require(metadata.isEmpty());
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

    /** 检查四个时间窗及固定头序的选择摘要，不能以 v1 清单套用新模型。 */
    private static void validateSelection(Manifest m,JsonNode report) throws Exception {
        require(MultiObjectivePolicy.POLICY_SHA.equals(m.policy) && m.policy.equals(report.path("policy").textValue())
                && report.path("schema").asInt()==2 && report.path("admitted").isBoolean() && report.get("admitted").asBoolean()
                && JSON.valueToTree(m.heads).equals(report.path("heads"))
                && m.weights.equals(List.of(.45,.25,.15,.15)) && m.repeatPenalty==.1 && m.fatiguePenalty==.08 && m.categoryLimit==2);
        var windows=report.path("windows");
        var edges=windows.path("boundaries");
        require(edges.isArray() && edges.size()==5 && count(windows,"horizon")>0);
        for(int i=0;i<5;i++) require(edges.get(i).isIntegralNumber() && (i==0 || edges.get(i).asLong()>edges.get(i-1).asLong()));
        var skipped=windows.path("skipped");
        require(skipped.isArray() && skipped.size()==3);
        long total=0;
        for(var n:skipped) {
            require(n.isIntegralNumber() && n.asLong()>=0);
            total=Math.addExact(total,n.asLong());
        }
        require(total==count(report,"embargoed"));
        var lines=new StringJoiner("\n");
        var selection=report.path("selection");
        require(selection.size()==5);
        for(int i=0;i<5;i++) {
            String head=m.heads.get(i);
            var s=selection.path(head);
            String method=s.path("method").textValue(),reason=s.path("reason").textValue();
            int fit=count(s,"nFit"),select=count(s,"nSelect");
            boolean enough=true;
            for(String split:List.of("train","calibration_fit","calibration_select","test")) {
                int size=count(report.path("splits"),split);
                var support=report.path("support").path(split).path(head);
                int n=count(support,"n");
                require(size>0 && n<=size && (!head.equals("click") || n==size));
                if(split.equals("calibration_fit")) require(n==fit);
                if(split.equals("calibration_select")) require(n==select);
                if(split.equals("test")) require(n==count(report.path("groups").path("all").path(head).path("raw"),"n"));
                if(!head.equals("watched") && split.startsWith("calibration_")) {
                    int positives=count(support,"positive");
                    require(positives<=n);
                    enough &= n>=30 && positives>=5 && n-positives>=5;
                }
            }
            double a=value(s,"a"),b=value(s,"b");
            require(a>=.25 && a<=4 && Math.abs(b)<=4 && a==value(report.path("slope"),i)
                    && b==value(report.path("offset"),i));
            require((head.equals("watched")?"CONTINUOUS":enough?"COMPARED":"INSUFFICIENT").equals(reason));
            require(method.equals("IDENTITY") ? a==1 && b==0 :
                    reason.equals("COMPARED") && (method.equals("TEMPERATURE") && b==0 || method.equals("AFFINE")));
            var comparison=s.path("comparisons").path(method);
            require(a==value(comparison,"a") && b==value(comparison,"b") && select==count(comparison,"n"));
            String bits=HexFormat.of().toHexDigits(Float.floatToIntBits((float)a))
                    +HexFormat.of().toHexDigits(Float.floatToIntBits((float)b));
            lines.add(String.join("|",head,method,reason,""+fit,""+select,bits));
        }
        require(ServingBundle.digest(lines.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)).equals(m.selection)
                && m.selection.equals(report.path("selectionSha").textValue()));
        validateGroups(report);
    }

    /** 在加载端按有效分母重算保护条件，不能只信总的通过标志。 */
    private static void validateGroups(JsonNode report) {
        for(String group:List.of("all","cold","warm","SHORT","MID","LONG","UNKNOWN")) {
            var audit=report.path("audits").path(group);
            require(audit.path("degraded").isArray() && audit.get("degraded").isEmpty());
            var sparse=JSON.createArrayNode();
            for(String head:MultiObjectivePolicy.HEADS) {
                var pair=report.path("groups").path(group).path(head);
                var raw=pair.path("raw");
                var after=pair.path("calibrated");
                int n=count(raw,"n");
                require(n==count(after,"n"));
                if(head.equals("watched")) {
                    if(n==0) sparse.add(head);
                    else require(value(after,"mse")<=value(raw,"mse") && value(after,"mae")==value(raw,"mae"));
                    continue;
                }
                int positive=count(raw,"positive");
                require(positive==count(after,"positive") && positive<=n);
                if(n<30 || positive<5 || n-positive<5) sparse.add(head);
                else require(value(after,"ece")<=value(raw,"ece")+1e-8
                        && value(after,"brier")<=value(raw,"brier")+1e-8
                        && value(after,"auc")>=value(raw,"auc")-1e-6);
            }
            require(sparse.equals(audit.path("insufficient")) && (!group.equals("all") || sparse.isEmpty()));
        }
    }

    private static int count(JsonNode row,String name) {
        var n=row.path(name);
        require(n.isIntegralNumber() && n.canConvertToInt() && n.intValue()>=0);
        return n.intValue();
    }

    private static double value(JsonNode row,Object key) {
        var v=key instanceof Integer i?row.path(i):row.path((String)key);
        require(v.isNumber() && Double.isFinite(v.doubleValue()));
        return v.doubleValue();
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
