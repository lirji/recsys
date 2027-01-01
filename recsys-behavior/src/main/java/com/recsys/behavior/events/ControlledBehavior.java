package com.recsys.behavior.events;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.common.behavior.LegacyDelivery;
import com.recsys.common.constant.ActionType;
import com.recsys.common.dto.BehaviorEvent;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** 仅服务层使用。授权上下文与客户端事件分开构造，不能从请求体反序列化授权。 */
public record ControlledBehavior(String clientEventId, BehaviorEvent event) {
    private static final ObjectMapper JSON = new ObjectMapper();

    /** 上游已核权的会话范围、主体、用户和可操作物品。 */
    public record Grant(String scope, String producer, long userId, long itemId) {
        public Grant {
            if (!valid(scope, 128) || !valid(producer, 200) || userId <= 0 || itemId <= 0) {
                throw new IllegalArgumentException("缺少可信行为授权");
            }
        }
    }

    /** 结果不明由调用方保留原号重试，绝不降级成旧入口写入。 */
    public enum Result {
        ACCEPTED("ACCEPTED"), DUPLICATE("DUPLICATE"), CONFLICT("CONFLICT"), REJECTED("REJECTED");

        private final String code;
        Result(String code) { this.code = code; }
        /** 返回持久化协议值。 */
        public String code() { return code; }
    }

    /** 曝光资格由服务端签发，过滤本人及独立交付专有号，禁止伪造曝光或无凭据点击。 */
    boolean allowed(Grant grant) {
        if (grant == null || event == null || event.userId() != grant.userId() || event.itemId() != grant.itemId()
                || !valid(clientEventId, 128) || event.action() == null || event.action() == ActionType.IMPRESSION
                || !Double.isFinite(event.value()) || event.ts() < 0) return false;
        String id = event.exposureId();
        return id == null ? event.action() != ActionType.CLICK
                : valid(id, 128) && !id.startsWith(BehaviorEventRepository.PERSONAL_PREFIX)
                && !id.startsWith(LegacyDelivery.PREFIX);
    }

    private static boolean valid(String text, int limit) {
        return text != null && !text.isBlank() && text.equals(text.strip()) && text.length() <= limit;
    }

    /** 固定顺序编码原始意图，省略由服务器重新归因的桶；零时间原样参与，避免重试随时钟变化。 */
    String digest() {
        try {
            byte[] bytes = JSON.writeValueAsBytes(new Object[]{"v1", event.userId(), event.itemId(),
                    event.action().name(), event.value(), event.scene(), event.ts(), event.exposureId()});
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException | JsonProcessingException ex) {
            throw new IllegalStateException("行为意图摘要不可用", ex);
        }
    }
}
