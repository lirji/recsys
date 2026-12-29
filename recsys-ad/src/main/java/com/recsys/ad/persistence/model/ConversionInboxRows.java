package com.recsys.ad.persistence.model;

/** 来源账户绑定、原号去重与独立业务效果，管理侧不直接读取持久对象。 */
public final class ConversionInboxRows {
    private ConversionInboxRows() {}
    public record Grant(String scope,String source,String organization,long advertiserId,String certificateSha,
                        String objective,boolean accepting,boolean reading,boolean independent) {}
    public record Alias(String scope,String source,String eventId,String effectId,String intent,boolean duplicate,long receivedMs) {}
    public record Effect(String scope,String effectId,String auditId,long advertiserId,String source,String mainEvent,
                         String businessKey,String intent,String subject,String objective,String deliveryRef,
                         String originalId,String adjustment,long amount,long occurredMs,long receivedMs,
                         String attribution,String settlement,String reason,int attempts,Long nextMs) {}
}
