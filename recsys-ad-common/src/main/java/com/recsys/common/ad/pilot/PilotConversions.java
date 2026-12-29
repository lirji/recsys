package com.recsys.common.ad.pilot;

import java.util.UUID;

/** 服务器回传使用去标识化订单、明细与主体。渠道身份由可信接入层填写。 */
public final class PilotConversions {
    private PilotConversions() {}
    public enum Adjustment { REPRICE, CANCEL, RETURN }
    public record Client(String source,String organization,long advertiserId,String certificateSha) {}
    public record Request(String orderRef,String orderLineRef,String subjectRef,String objective,
                          long occurredAt,String value,String currency,UUID deliveryProof,
                          UUID adjustsEventId,Adjustment adjustment) {}
    public record Receipt(UUID eventId,String acceptance,String attribution,String settlement,Long nextCheckAt) {}
    public record View(UUID id,String sourceLabel,String objective,String adjustment,String acceptance,
                       String attribution,String settlement,String reason,long occurredAt,long acceptedAt,Long nextCheckAt) {}
    public record Outcome(String trial,String subjectRef,String objective,boolean positive,Long occurredAt,
                          long watermarkAt,String evidenceSha) {}

    public interface Inbox {
        /** 来源号和业务号分别去重。 */
        Receipt receive(Client peer,UUID id,Request request);
        /** 原来源只读核对，不改写已接受事件。 */
        Receipt query(Client peer,UUID id);
        /** 独立成熟结果必须包括无曝光用户和显式阴性。 */
        void observe(Client peer,UUID id,Outcome row);
    }
}
