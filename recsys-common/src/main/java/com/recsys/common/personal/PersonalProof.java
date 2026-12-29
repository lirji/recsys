package com.recsys.common.personal;

import com.recsys.common.exposure.NaturalQualification.Policy;

import java.util.UUID;

/** 内部回执资格。内容由推荐服务权威记录构造，不允许浏览器自行补字段。 */
public record PersonalProof(PersonalIdentity person, UUID operationId, UUID deliveryId, UUID exposureId,
                            UUID receiptRef, long userId, long itemId, int position, String category,
                            String scene, String bucket, String experimentVersion, String requested, String served,
                            String reason, String artifact, String traffic, Policy policy, long issuedMs,
                            long expiresMs, boolean measure, UUID sessionRef, boolean sessions) {
    /** 绑定来源、原物品和位置，禁止空响应被反序列化为可接受资格。 */
    public PersonalProof {
        if (person==null || operationId==null || deliveryId==null || exposureId==null || receiptRef==null
                || userId<1 || itemId<1 || position<1 || position>50 || scene==null || scene.isBlank() || bucket==null
                || experimentVersion==null || experimentVersion.isBlank() || requested==null || served==null || reason==null
                || !("VERIFIED_VISIBLE".equals(traffic) || "ISOLATED".equals(traffic)) || policy==null
                || issuedMs<=0 || expiresMs<=issuedMs || expiresMs-issuedMs!=policy.ttlMs()) {
            throw new IllegalArgumentException("交付资格不完整");
        }
    }

    /** 内部调用只能按三元绑定查资格，不能按最近用户行为近似归因。 */
    public record Request(PersonalIdentity person,UUID exposureId,UUID receiptRef) {
        public Request {
            if(person==null || exposureId==null || receiptRef==null) throw new IllegalArgumentException("缺少资格引用");
        }
    }

    /** 仅输出可定位的操作编号，不记录主体、偏好和回执凭据。 */
    @Override public String toString() { return "PersonalProof[operationId="+operationId+"]"; }
}
