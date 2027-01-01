package com.recsys.behavior;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.behavior.events.ControlledBehavior;
import com.recsys.common.constant.ActionType;
import com.recsys.common.dto.BehaviorEvent;
import com.recsys.common.error.ErrorCode;
import com.recsys.platform.web.PublicHttpException;
import jakarta.servlet.http.HttpServletRequest;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static com.recsys.platform.web.PersonalRequests.*;

/** 独立解析新版协议，避免旧接口的类型转换和未知属性策略影响事件摘要及权限判断。 */
final class BehaviorBatchInput {
    private static final int MAX_BYTES = 1024 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(3)
                    .maxStringLength(1024).maxNumberLength(32).build())
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private BehaviorBatchInput() {}

    /** 分块传输也执行相同的字节上限。整批结构合法前不会进入写事务。 */
    static List<ControlledBehavior> read(HttpServletRequest request) {
        noQuery(request);
        input(request.getHeader("Content-Encoding") == null);
        try {
            byte[] bytes = request.getInputStream().readNBytes(MAX_BYTES + 1);
            if (bytes.length > MAX_BYTES) throw new PublicHttpException(ErrorCode.PAYLOAD_TOO_LARGE);
            var array = JSON.readTree(bytes);
            input(array.isArray() && !array.isEmpty() && array.size() <= 1000);
            var events = new ArrayList<ControlledBehavior>(array.size());
            for (var node : array) events.add(parse(node));
            return events;
        } catch (IOException invalid) {
            throw badRequest();
        }
    }

    private static ControlledBehavior parse(JsonNode node) {
        input(node.isObject());
        fields(node, "clientEventId", "userId", "itemId", "action", "value", "scene", "bucket", "ts", "exposureId");
        String id = text(node, "clientEventId", 128);
        long user = integer(node.path("userId"));
        long item = integer(node.path("itemId"));
        long ts = node.has("ts") ? integer(node.get("ts")) : 0;
        input(user > 0 && item > 0 && ts >= 0);
        ActionType action;
        try {
            action = ActionType.valueOf(text(node, "action", 16));
        } catch (IllegalArgumentException invalid) {
            throw badRequest();
        }
        input(!node.has("value") || node.get("value").isNumber());
        double value = node.path("value").asDouble(0);
        input(Double.isFinite(value));
        var event = new BehaviorEvent(user, item, action, value, optional(node, "scene", 1024),
                optional(node, "bucket", 1024), ts, optional(node, "exposureId", 128));
        return new ControlledBehavior(id, event);
    }

    private static long integer(JsonNode value) {
        input(value.isIntegralNumber() && value.canConvertToLong());
        return value.longValue();
    }

    private static String optional(JsonNode node, String name, int limit) {
        return node.hasNonNull(name) ? text(node, name, limit) : null;
    }
}
