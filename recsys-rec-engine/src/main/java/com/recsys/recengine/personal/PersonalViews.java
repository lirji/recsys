package com.recsys.recengine.personal;

import java.util.List;

/** 本人接口只交付当前仍可见的内容和限定动作，不公开权重、实验分桶或内部用户号。 */
public final class PersonalViews {
    private PersonalViews() {}

    public record Item(String itemId,int position,String title,String category,String description,String exposureId,String receiptRef,
                       String reasonRef) {}
    public record View(String operationId,String deliveryId,String state,String policyVersion,int minRatioBps,
                       int minDurationMs,Long issuedAt,Long expiresAt,boolean measurable,boolean degraded,
                       String emptyReason,List<Item> items) {}
    public record Explanation(String templateCode,String safeLabel,boolean actionAllowed) {}
    public record Rule(String ruleId,String kind,String targetType,String target,Long expiresAt,String version) {}
    public record Page(String revision,boolean writable,boolean sessions,List<Rule> items,String nextCursor) {}
    public record Receipt(String commandId,String state,String kind,String ruleId,String revision) {}
}
