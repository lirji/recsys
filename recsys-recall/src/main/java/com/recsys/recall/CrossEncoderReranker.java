package com.recsys.recall;

import ai.onnxruntime.*;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import com.recsys.common.query.TitleTerms;

import java.nio.file.*;
import java.util.*;

/** 在同一次推理中让查询与候选标题相互注意。只读取授权目录的独立隔离模型。 */
public final class CrossEncoderReranker implements AutoCloseable {
    static final String TOKENIZER=TitleTerms.VERSION+"/pair-codepoints-4093-head24-tail8-v1";
    private static final ObjectMapper JSON=new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES,
                    DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS);
    private record Manifest(int schema,String source,String scope,String dataset,String tokenizer,String model,
                            int trainingFamilies,int heldoutFamilies,double correct,List<Double> probe) {}
    private final OrtSession session;
    private final String pin;

    private CrossEncoderReranker(OrtSession session,String pin) {
        this.session=session;
        this.pin=pin;
    }

    /** 固定模型、编码器、输入输出、动态批和独立导出的参考输出。 */
    public static CrossEncoderReranker load(Path dir,String sha,String scope,String dataset) throws Exception {
        require(dir.isAbsolute() && dir.normalize().equals(dir) && Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS)
                && scope.matches("[a-zA-Z0-9_-]{1,48}") && dataset.matches("[0-9a-f]{64}"));
        var m=JSON.readValue(RecallArtifacts.verifiedBytes(dir.resolve("pair.json"),sha,16384),Manifest.class);
        require(m.schema==1 && "SANDBOX".equals(m.source) && scope.equals(m.scope) && dataset.equals(m.dataset)
                && TOKENIZER.equals(m.tokenizer) && m.trainingFamilies>=500 && m.heldoutFamilies>=100
                && m.correct>=.95 && m.correct<=1 && m.probe.size()==4);
        var data=RecallArtifacts.verifiedBytes(dir.resolve("pair.onnx"),m.model,32*1024*1024);
        OrtSession session;
        try(var opts=new OrtSession.SessionOptions()) {
            opts.setIntraOpNumThreads(1);
            opts.setInterOpNumThreads(1);
            session=OrtEnvironment.getEnvironment().createSession(data,opts);
        }
        try {
            check(session.getInputInfo(),"pair",OnnxJavaType.INT64,64);
            check(session.getOutputInfo(),"relevance",OnnxJavaType.FLOAT,1);
            var model=new CrossEncoderReranker(session,sha);
            var output=model.predict("月光灯塔",List.of("月光灯塔 (1997)","雪原","灯塔旁的月光","Lighthouse"));
            for(int i=0;i<4;i++) require(Math.abs(m.probe.get(i)-output.get(i))<2e-6);
            require(output.getFirst()>output.get(1));
            model.predict("单行",List.of("单行测试"));
            return model;
        } catch(Exception e) {
            session.close();
            throw e;
        }
    }

    private static void check(Map<String,NodeInfo> tensors,String name,OnnxJavaType type,int cols) {
        require(tensors.keySet().equals(Set.of(name)) && tensors.get(name).getInfo() instanceof TensorInfo t
                && t.type==type && t.getShape().length==2 && t.getShape()[0]<0 && t.getShape()[1]==cols);
    }
    private static void require(boolean valid) {
        if(!valid) throw new IllegalArgumentException("检索精排模型契约不符");
    }

    /** 过长的候选保留末尾年份，生僻字以码点编码。 */
    static long[] encode(String text) {
        int[] cps=TitleTerms.normalize(text).codePoints().toArray();
        require(cps.length!=0);
        var out=new long[32];
        for(int i=0;i<Math.min(cps.length,32);i++) {
            int j=cps.length>32 && i>=24?cps.length-32+i:i;
            out[i]=1+cps[j]%4093;
        }
        return out;
    }

    /** 在已完成硬过滤的最多 64 个候选上推理，任意一项不合法时放弃全批。 */
    public List<Double> predict(String query,List<String> titles) throws OrtException {
        require(!titles.isEmpty() && titles.size()<=64);
        long[][] batch=new long[titles.size()][64];
        var q=encode(query);
        for(int i=0;i<titles.size();i++) {
            System.arraycopy(q,0,batch[i],0,32);
            System.arraycopy(encode(titles.get(i)),0,batch[i],32,32);
        }
        try(var in=OnnxTensor.createTensor(OrtEnvironment.getEnvironment(),batch);
            var result=session.run(Map.of("pair",in))) {
            var scores=(float[][])result.get(0).getValue();
            require(scores.length==titles.size());
            var output=new ArrayList<Double>(scores.length);
            for(var row:scores) {
                require(row.length==1 && row[0]>=0 && row[0]<=1);
                output.add((double)row[0]);
            }
            return List.copyOf(output);
        }
    }

    /** 只向运维证据提供清单摘要。 */
    public String pin() { return pin; }
    @Override public void close() throws OrtException { session.close(); }
}
