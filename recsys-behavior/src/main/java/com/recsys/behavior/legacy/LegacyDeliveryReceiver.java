package com.recsys.behavior.legacy;

import com.recsys.common.behavior.LegacyDelivery;
import com.recsys.platform.security.*;
import com.recsys.platform.web.DeliveryEnvelope;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import static com.recsys.platform.web.PersonalRequests.response;

/** 仅受理固定内部交付角色；接收事务提交成功才会生成 HTTP 确认。 */
@RestController
@ConditionalOnProperty(name="recsys.legacy-delivery.enabled",havingValue="true")
public final class LegacyDeliveryReceiver {
    private final LegacyDeliveryInbox inbox;
    private final AuthProperties security;
    public LegacyDeliveryReceiver(LegacyDeliveryInbox inbox,AuthProperties security) {
        this.inbox=inbox;this.security=security;
    }

    /** 禁止客户端通过网关写入旧交付。 */
    @PostMapping(value=LegacyDelivery.PATH+LegacyDelivery.ACCEPT,consumes="application/json",produces="application/json")
    public ResponseEntity<LegacyDelivery.Ack> accept(@RequestBody DeliveryEnvelope message) {
        PersonalAccess.requireService(security,LegacyDelivery.ENGINE);
        return response(inbox.accept(message),false);
    }
}
