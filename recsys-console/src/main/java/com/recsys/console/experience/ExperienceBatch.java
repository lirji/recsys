package com.recsys.console.experience;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import com.recsys.console.persistence.mapper.primary.ExperienceMapper.Bucket;
import com.recsys.platform.web.PublicHttpException;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.*;
import static com.recsys.common.error.ErrorCode.BAD_REQUEST;

/** 严格逐字段解析，绝不让宽松 DTO 绑定吞掉多余的个人信息。 */
record ExperienceBatch(String build, BigDecimal rate, int bytes, int size, Map<Bucket,Integer> groups) {
    private static final ObjectReader JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .readerFor(JsonNode.class);
    private static final Set<String> ROUTES = Set.of("/recommend","/search","/search-ads","/feed","/query",
            "/recall-lab","/strategy-lab","/user-interests","/experiment","/bucket-board","/advertiser","/reports",
            "/overview","/user360","/diagnosis","/alerts","/ops","/advertiser/ad/:adId","/advertiser/:id",
            "/advertiser/:id/report","/advertiser/:advId/ads","/reports/:category");
    private static final Set<String> TIMES = Set.of("lt100","lt500","lt1000","lt2500","lt4000","ge4000");

    private static void valid(boolean condition) {
        if (!condition) throw new PublicHttpException(BAD_REQUEST);
    }

    private static String text(JsonNode node,String key) {
        valid(node.path(key).isTextual());
        return node.get(key).textValue();
    }

    /** 同一批只允许一个构建和一个采样率，所有事件校验通过后才允许进入事务。 */
    static ExperienceBatch parse(byte[] body) {
        valid(body.length > 0 && body.length <= 32768);
        JsonNode root;
        try { root=JSON.readValue(body); }
        catch (IOException | ArithmeticException malformed) { throw new PublicHttpException(BAD_REQUEST); }
        valid(root != null && root.isObject() && root.size()==1);
        JsonNode events=root.path("events");
        valid(events.isArray() && events.size()>=1 && events.size()<=20);
        String build=text(events.get(0),"build");
        valid(build.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,47}"));
        BigDecimal rate=events.get(0).path("sampleRate").decimalValue();
        valid(rate.signum()>0 && rate.compareTo(BigDecimal.ONE)<=0);
        Map<Bucket,Integer> groups=new LinkedHashMap<>();
        for (JsonNode event:events) {
            valid(event.size()==7 && build.equals(text(event,"build")) && event.path("sampleRate").isNumber()
                    && rate.compareTo(event.get("sampleRate").decimalValue())==0);
            String route=text(event,"routeTemplate"), metric=text(event,"metric"), value=text(event,"valueBucket");
            String result=text(event,"resultClass"), device=text(event,"deviceClass");
            valid(ROUTES.contains(route) && Set.of("mobile","desktop").contains(device));
            valid(switch (metric) {
                case "http","firstRead" -> TIMES.contains(value) && Set.of("ok","network","client","server").contains(result);
                case "navigation","INP","LCP" -> TIMES.contains(value) && result.equals("ok");
                case "CLS" -> Set.of("clsLow","clsMid","clsHigh").contains(value) && result.equals("ok");
                case "renderError" -> value.equals("error") && result.equals("render");
                default -> false;
            });
            groups.merge(new Bucket(build,route,metric,value,result,device),1,Integer::sum);
        }
        return new ExperienceBatch(build,rate,body.length,events.size(),Map.copyOf(groups));
    }
}
