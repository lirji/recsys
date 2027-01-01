package com.recsys.recengine.experiment;

import com.fasterxml.jackson.databind.*;
import com.recsys.common.error.ErrorCode;
import com.recsys.platform.web.PublicHttpException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/** 冻结静态基线、变体次序和参数。公开投影不能作为还原分桶行为的依据。 */
final class VersionPayload {
    static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    final ExperimentProperties base;
    final Map<String,Object> overrides;
    final Map<String,Object> snapshot;

    VersionPayload(ExperimentProperties base, Map<String,?> raw) {
        this.base = base;
        check(base.getLayers().size() <= 64 && raw.size() <= 1024);
        var normalized = new TreeMap<String,Object>();
        var names = new HashSet<String>();
        var layers = new LinkedHashMap<String,Object>();
        boolean enabled = bool(raw, normalized, names, "enabled", base.isEnabled());
        base.getLayers().forEach((layer, data) -> {
            id(layer);
            check(data.getSalt()!=null && data.getSalt().length() <= 128
                    && (data.getSalt().isEmpty() || !data.getSalt().isBlank())
                    && data.getSalt().codePoints().noneMatch(c->Character.isISOControl(c) || Character.getType(c)==Character.FORMAT));
            boolean active = bool(raw, normalized, names, layer+".enabled", true);
            var weights = new LinkedHashMap<String,Integer>();
            check(data.getVariants().size() <= 128);
            for (var v : data.getVariants()) {
                String key = layer+"."+id(v.getName())+".weight";
                check(names.add(key) && !weights.containsKey(v.getName()));
                int w = v.getWeight();
                check(w>=0 && w<=100);
                if(raw.containsKey(key)) {
                    String text=String.valueOf(raw.get(key));
                    check(key.length()<=120 && text.matches("0|[1-9][0-9]?|100"));
                    w=Integer.parseInt(text);
                    normalized.put(key,w);
                }
                weights.put(v.getName(),w);
            }
            layers.put(layer, Map.of("enabled",active,"salt",data.getSalt(),"variants",weights));
        });
        check(normalized.size()==raw.size());
        overrides=Collections.unmodifiableMap(normalized);
        snapshot=Map.of("staticEnabled",base.isEnabled(),"enabled",enabled,
                "staticLayers",layers,"overrides",normalized);
    }

    /** 与 ExperimentService 的开关、零权重退首臂及动态参数约定一致。 */
    boolean usesOnnx(String fallback) {
        return usesRank(fallback,"onnx"::equalsIgnoreCase);
    }

    /** 其他模型尚无逐实例准入证据，未覆盖的策略不能借用 ONNX 探针。 */
    boolean unverifiedRank(String fallback) {
        return usesRank(fallback, name -> !"v1".equalsIgnoreCase(name) && !"rule".equalsIgnoreCase(name)
                && !"onnx".equalsIgnoreCase(name));
    }

    private boolean usesRank(String fallback, java.util.function.Predicate<String> test) {
        var layer = base.getLayers().get("rank");
        if (layer == null || layer.getVariants().isEmpty()) return test.test(fallback);
        var variants = layer.getVariants();
        boolean enabled = (boolean) overrides.getOrDefault("enabled", base.isEnabled())
                && (boolean) overrides.getOrDefault("rank.enabled", true);
        boolean weighted = false;
        if (enabled) {
            for (var variant : variants) {
                int weight = (int) overrides.getOrDefault("rank." + variant.getName() + ".weight", variant.getWeight());
                if (weight <= 0) continue;
                weighted = true;
                if (test.test(strategy(variant, fallback))) return true;
            }
        }
        return !weighted && test.test(strategy(variants.getFirst(), fallback));
    }

    /** 关闭实验或只有首臂可达时允许安全退回。其余变更需要绑定目标配置的有效审批。 */
    boolean distributes() {
        if (!Boolean.TRUE.equals(snapshot.get("enabled"))) return false;
        return base.getLayers().entrySet().stream().anyMatch(entry -> {
            var name = entry.getKey();
            return Boolean.TRUE.equals(overrides.getOrDefault(name+".enabled",true))
                && entry.getValue().getVariants().stream().skip(1).anyMatch(v ->
                    (int)overrides.getOrDefault(name+"."+v.getName()+".weight",v.getWeight())>0);
        });
    }

    private static String strategy(ExperimentProperties.Variant variant, String fallback) {
        String strategy = variant.getParams() == null ? null : variant.getParams().get("strategy");
        return strategy == null || strategy.isBlank() ? fallback : strategy;
    }

    private static boolean bool(Map<String,?> input,Map<String,Object> values,Set<String> names,String key,boolean fallback) {
        check(names.add(key));
        if(!input.containsKey(key)) return fallback;
        String value=String.valueOf(input.get(key));
        check(key.length()<=120 && Set.of("true","false").contains(value));
        values.put(key,Boolean.valueOf(value));
        return Boolean.parseBoolean(value);
    }

    static String id(String s) {
        check(s!=null && !Set.of("constructor","prototype","__proto__").contains(s) && s.matches("[A-Za-z0-9][A-Za-z0-9_.:-]{0,119}"));
        return s;
    }

    static void checkCommandId(String command) {
        check(command!=null && command.matches("(?i)[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}"));
    }

    static void check(boolean ok) {
        if(!ok) throw new PublicHttpException(ErrorCode.VALIDATION_FAILED);
    }

    static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch(Exception failure) { throw new IllegalStateException(failure); }
    }

    static String encode(Object value) {
        try { return JSON.writeValueAsString(value); }
        catch(Exception failure) { throw new IllegalStateException(failure); }
    }

    static JsonNode parse(String value) {
        try { return JSON.readTree(value); }
        catch(Exception failure) { throw new PublicHttpException(ErrorCode.VALIDATION_FAILED); }
    }

    String frozen() {
        // 保留层迭代顺序，PG 存原文本，不通过 jsonb 重排。
        return encode(List.of(base,overrides));
    }

    static VersionPayload restore(String value,String checksum) {
        if(!digest(value).equals(checksum)) throw new PublicHttpException(ErrorCode.SERVICE_UNAVAILABLE);
        var tree=parse(value);
        return new VersionPayload(JSON.convertValue(tree.get(0),ExperimentProperties.class),
                JSON.convertValue(tree.get(1),new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){}));
    }

    /** 请求从原始字节独立解码，避免 Jackson 宽松转换、重复键和额外字段。 */
    record Intent(String commandId,String expected,String action,String target,Map<String,Object> changes) {
        String fingerprint() { return digest(encode(this)); }
        static Intent read(byte[] bytes) {
            check(bytes.length<=512*1024);
            JsonNode body;
            try { body=JSON.readTree(bytes); } catch(Exception e) { throw new PublicHttpException(ErrorCode.BAD_REQUEST); }
            check(body!=null && body.isObject());
            String command=body.path("commandId").textValue();
            checkCommandId(command);
            String expected=id(body.path("expectedVersion").textValue());
            String action=id(body.path("action").textValue());
            String target=null;
            var patch=new TreeMap<String,Object>();
            switch(action) {
                case "CLEAR" -> check(body.size()==3);
                case "ROLLBACK" -> {
                    target=id(body.path("targetVersion").textValue());
                    check(body.size()==4 && !expected.equals(target));
                }
                case "APPLY" -> {
                    JsonNode change=body.path("changes");
                    check(body.size()==4 && change.isObject());
                    enabled(change,"enabled",patch);
                    var layers=change.path("layers");
                    check(layers.isArray() && layers.size()<=64 && (change.has("enabled") || !layers.isEmpty()));
                    Set<String> seen=new HashSet<>();
                    for(var row:layers) {
                        String name=id(row.path("layer").textValue());
                        check(seen.add(name));
                        enabled(row,name+".enabled",patch);
                        var weights=row.path("weights");
                        check(weights.isArray() && weights.size()<=128 && (row.has("enabled") || !weights.isEmpty()));
                        for(var weight:weights) {
                            String key=name+"."+id(weight.path("variant").textValue())+".weight";
                            JsonNode value=weight.path("value");
                            check(weight.size()==2 && value.isIntegralNumber() && value.canConvertToInt()
                                    && value.intValue()>=0 && value.intValue()<=100 && !patch.containsKey(key));
                            // 保留原层与变体边界，防止点号造成不同意图共用同一键。
                            patch.put(key,List.of(name,weight.path("variant").textValue(),value.intValue()));
                        }
                    }
                }
                default -> check(false);
            }
            return new Intent(command,expected,action,target,patch);
        }
        private static void enabled(JsonNode object,String key,Map<String,Object> patch) {
            int count=key.equals("enabled")?1:2;
            if(object.has("enabled")) {
                check(object.get("enabled").isBoolean());
                patch.put(key,object.get("enabled").booleanValue());
                count++;
            }
            check(object.size()==count);
        }
    }

    VersionPayload change(Intent command) {
        var values=new TreeMap<>(overrides);
        if(command.action().equals("CLEAR")) values.clear();
        command.changes().forEach((key,v)->{
            if(v instanceof List<?> spec) {
                var layer=base.getLayers().get(spec.get(0));
                check(layer!=null && layer.getVariants().stream().anyMatch(x->x.getName().equals(spec.get(1))));
                values.put(key,spec.get(2));
            } else values.put(key,v);
        });
        return new VersionPayload(base,values);
    }
}
