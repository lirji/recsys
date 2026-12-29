package com.recsys.recengine.legacy;

import com.recsys.common.behavior.LegacyDelivery;
import com.recsys.platform.security.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import static com.recsys.platform.web.PersonalRequests.response;

/** 旧交付权威只对签名行为服务开放，外部网关无该路由。 */
@RestController
@ConditionalOnProperty(name="recsys.legacy-delivery.enabled",havingValue="true")
public final class LegacyDeliveryProofController {
    private final LegacyDeliveryStore store;
    private final AuthProperties security;
    public LegacyDeliveryProofController(LegacyDeliveryStore store,AuthProperties security) {
        this.store=store;this.security=security;
    }

    /** 受权服务可以为快速点击核对尚未投影的交付。 */
    @PostMapping(value=LegacyDelivery.PATH+LegacyDelivery.LOOKUP,consumes="application/json",produces="application/json")
    public ResponseEntity<LegacyDelivery.Proof> lookup(@RequestBody LegacyDelivery.Query query) {
        PersonalAccess.requireService(security,LegacyDelivery.BEHAVIOR);
        return response(store.lookup(query),false);
    }
}
