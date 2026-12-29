package com.recsys.advertiser.pilot;

import com.fasterxml.jackson.core.*;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.cfg.*;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import com.fasterxml.jackson.databind.type.LogicalType;
import com.recsys.common.error.ErrorCode;
import com.recsys.platform.web.PublicHttpException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.*;

import java.io.IOException;
import java.util.Set;

import static com.recsys.platform.web.PersonalRequests.*;

/** 管理与来源命令都限制体积、层级、重复字段及类型。业务长整型一律作为十进制文本返回。 */
public final class PilotHttp {
    private static final ObjectMapper JSON=mapper();
    private PilotHttp() {}

    private static ObjectMapper mapper() {
        var limits=StreamReadConstraints.builder().maxStringLength(512).maxNumberLength(20).maxNestingDepth(5).build();
        var types=new SimpleModule().addSerializer(Long.class,ToStringSerializer.instance)
                .addSerializer(Long.TYPE,ToStringSerializer.instance);
        var json=JsonMapper.builder(JsonFactory.builder().streamReadConstraints(limits)
                        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES,
                        DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
                .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT).addModule(types).build();
        for(var kind:new CoercionInputShape[]{CoercionInputShape.Integer,CoercionInputShape.Float,CoercionInputShape.Boolean})
            json.coercionConfigFor(LogicalType.Textual).setCoercion(kind,CoercionAction.Fail);
        return json;
    }

    /** 不接收任何调用方提供的类型、角色或扩展属性。 */
    public static <T> T command(HttpServletRequest req,Class<T> target) {
        noQuery(req);
        input(req.getHeader("Content-Encoding")==null && req.getHeader("Content-Disposition")==null);
        try {
            byte[] bytes=req.getInputStream().readNBytes(4097);
            if(bytes.length>4096) throw new PublicHttpException(ErrorCode.PAYLOAD_TOO_LARGE);
            var node=JSON.readTree(bytes);
            input(node!=null && node.isObject());
            validate(node,target);
            return JSON.treeToValue(node,target);
        } catch(IOException invalid) {throw badRequest();}
    }

    private static void validate(JsonNode node,Class<?> type) {
        for(var field:type.getRecordComponents()) {
            var value=node.get(field.getName());
            var t=field.getType();
            if(value==null || value.isNull()) {input(!t.isPrimitive());continue;}
            if(t==Long.class || t==long.class) {
                input(value.isTextual() && value.textValue().matches("0|[1-9][0-9]{0,18}")
                        || value.isIntegralNumber() && value.canConvertToLong() && value.longValue()>=0
                        && value.longValue()<=9007199254740991L);
            } else if(t==int.class || t==Integer.class) input(value.isIntegralNumber() && value.canConvertToInt());
            else if(t==boolean.class) input(value.isBoolean());
            else if(t==java.util.UUID.class) {input(value.isTextual());uuid(value.textValue());}
            else if(t.isRecord()) {input(value.isObject());validate(value,t);}
            else input(value.isTextual());
        }
    }

    /** 分页拒绝重复键、空键及未声明的跨范围参数。 */
    public static void query(HttpServletRequest req,String... names) {
        var allowed=Set.of(names);
        req.getParameterMap().forEach((key,values)->input(allowed.contains(key) && values.length==1
                && !values[0].isBlank() && values[0].length()<=128));
    }

    /** 独立响应序列化不改变既有广告命令接口的数字格式。 */
    public static ResponseEntity<JsonNode> reply(Object value,boolean pending) {
        return response(JSON.valueToTree(value),pending);
    }
}
