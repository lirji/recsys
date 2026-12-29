package com.recsys.platform.web;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.common.behavior.LegacyDelivery;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

import static com.recsys.platform.web.PersonalRequests.*;

/** 以提交时的字节作为发送内容，收件方同时核对版本、摘要、归属与消息身份。 */
public record DeliveryEnvelope(String payload,String digest) {
    private static final ObjectMapper JSON=new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                    DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES,DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
            .enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION);

    /** 摘要用于重放时比对原文，服务认证由请求签名承担。 */
    public static DeliveryEnvelope freeze(LegacyDelivery batch) {
        try {
            String payload=JSON.writeValueAsString(batch);
            return new DeliveryEnvelope(payload,sha(payload));
        } catch(java.io.IOException error) { throw unavailable(); }
    }

    /** 不允许外层记录与内层消息指向不同范围。 */
    public LegacyDelivery verify(String scope) {
        if(payload==null || payload.length()>1_048_576 || !sha(payload).equals(digest)) throw badRequest();
        try {
            var result=JSON.readValue(payload,LegacyDelivery.class);
            if(result==null || !result.scope().equals(scope)) throw denied();
            if(!payload.equals(JSON.writeValueAsString(result))) throw badRequest();
            return result;
        } catch(java.io.IOException error) { throw badRequest(); }
    }

    private static String sha(String json) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.getBytes(StandardCharsets.UTF_8)));
        } catch(NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    /** 不在日志中复述交付内容。 */
    @Override public String toString() { return "DeliveryEnvelope[redacted]"; }
}
