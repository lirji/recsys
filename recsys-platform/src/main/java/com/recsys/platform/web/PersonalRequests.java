package com.recsys.platform.web;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.common.error.ErrorCode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;

import java.io.IOException;
import java.util.Set;
import java.util.UUID;

/** 本人接口不接收任何自由扩展字段，拒绝重复属性和身份参数，响应即使经代理也不可缓存。 */
public final class PersonalRequests {
    private static final ObjectMapper JSON=new ObjectMapper(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(6).maxStringLength(1024)
                    .maxNumberLength(20).build()).enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private PersonalRequests() {}

    /** 禁止在查询串附加指定主体、组织或测量字段。 */
    public static void noQuery(HttpServletRequest request) { input(request.getQueryString()==null); }

    /** 直连服务和通过网关的请求均限制为一个有界 JSON 对象。 */
    public static JsonNode body(HttpServletRequest request,String... names) {
        noQuery(request);
        input(request.getHeader("Content-Encoding")==null);
        try {
            var bytes=request.getInputStream().readNBytes(4097);
            if(bytes.length>4096) throw new PublicHttpException(ErrorCode.PAYLOAD_TOO_LARGE);
            var n=JSON.readTree(bytes);
            input(n!=null && n.isObject());
            fields(n,names);
            return n;
        } catch(IOException invalid) { throw new PublicHttpException(ErrorCode.BAD_REQUEST); }
    }

    /** 不同动作各自指定最小字段集合。 */
    public static void fields(JsonNode n,String... names) {
        var allowed=Set.of(names);
        n.fieldNames().forEachRemaining(key->input(allowed.contains(key)));
    }

    /** 仅接受规范、不可拆分的 UUID 文本。 */
    public static UUID uuid(String text) {
        try {
            UUID id=UUID.fromString(text);
            input(id.toString().equals(text));
            return id;
        } catch(IllegalArgumentException | NullPointerException invalid) {
            throw new PublicHttpException(ErrorCode.BAD_REQUEST);
        }
    }

    /** 限长字符串不隐式转换数字和布尔值。 */
    public static String text(JsonNode n,String field,int max) {
        String v=n.path(field).textValue();
        input(v!=null && v.length()<=max && !v.isBlank() && v.strip().equals(v)
                && v.chars().noneMatch(Character::isISOControl)
                && java.nio.charset.StandardCharsets.UTF_8.newEncoder().canEncode(v));
        return v;
    }

    /** 64 位业务编号和乐观版本均按十进制字符串传递。 */
    public static long decimal(JsonNode n,String field,boolean zero) {
        var raw=text(n,field,19);
        input(zero && raw.equals("0") || raw.matches("[1-9][0-9]{0,18}"));
        try { return Long.parseLong(raw); }
        catch(NumberFormatException invalid) { throw new PublicHttpException(ErrorCode.BAD_REQUEST); }
    }

    /** 可见时长、比例和页大小只接受整数。 */
    public static int number(JsonNode n,String field,int min,int max) {
        JsonNode v=n.path(field);
        input(v.isIntegralNumber() && v.canConvertToInt() && v.intValue()>=min && v.intValue()<=max);
        return v.intValue();
    }

    /** 受理中和已确认的结果使用不同状态。 */
    public static <T> ResponseEntity<T> response(T value,boolean pending) {
        return ResponseEntity.status(pending?202:200).cacheControl(CacheControl.noStore()).body(value);
    }

    /** 统一的输入校验边界。 */
    public static void input(boolean ok) { if(!ok) throw badRequest(); }
    public static PublicHttpException badRequest() { return new PublicHttpException(ErrorCode.BAD_REQUEST); }
    public static PublicHttpException denied() { return new PublicHttpException(ErrorCode.FORBIDDEN); }
    public static PublicHttpException missing() { return new PublicHttpException(ErrorCode.NOT_FOUND); }
    public static PublicHttpException conflict() { return new PublicHttpException(ErrorCode.CONFLICT); }
    public static PublicHttpException unavailable() { return new PublicHttpException(ErrorCode.SERVICE_UNAVAILABLE); }
}
