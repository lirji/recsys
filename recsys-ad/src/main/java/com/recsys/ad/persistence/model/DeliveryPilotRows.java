package com.recsys.ad.persistence.model;

/** 签发、可见、收费与可靠事件全部在同一物理库内核对。 */
public final class DeliveryPilotRows {
    private DeliveryPilotRows() {}
    public record Placement(String scope,String source,String placement,String charge,String keyword,long floorMicros,
                            int perAd,int perOwner,String trial,Long trialOwner,boolean issuing,boolean receiving) {}
    public record Member(long userId,Long audienceId,boolean active) {}
    public record Operation(String scope,String opId,String source,String subject,String device,String placement,
                            String contextId,String intent,byte[] proposal,String digest,String trial,String state,
                            String reason,long createdMs,long deadlineMs) {}
    public record Qualification(String scope,String ref,String opId,String source,String subject,long advertiserId,
                                long adId,long campaignId,long groupId,long generation,int positionNo,String charge,
                                long amount,int dayId,long issuedMs,long expiresMs,Long visibleMs,String state,
                                Long terminalMs,String settlement) {}
    public record Proof(String scope,String commandId,String ref,String intent,String kind,boolean accepted,long acceptedMs) {}
    public record Frequency(long ads,long total) {}
    public record Event(String scope,String eventId,String ref,String kind,byte[] payload,String digest,
                        long createdMs,long nextMs,int attempt,Long sentMs) {}
}
