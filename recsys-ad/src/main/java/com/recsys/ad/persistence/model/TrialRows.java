package com.recsys.ad.persistence.model;

/** 隔离随机试验持久字段。受信采集方提供去标识化主体，建模端只拿用户级统计。 */
public final class TrialRows {
    private TrialRows() {}
    public record Policy(String scope,String trial,String source,long advertiserId,String objective,String outcomeSource,
                         String salt,String modelSha,long startMs,long endMs,long horizonMs,int treatmentBps,int validationBps,
                         int toleranceBps,int minimumArm,boolean admission,boolean observation,boolean review) {}
    public record Participant(String scope,String trial,String subject,boolean treatment,boolean validation,long firstMs,
                              long matureMs,int scorePpm) {}
    public record Opportunity(String scope,String operationId,String trial,String source,long advertiserId,String subject,
                              long adId,boolean treatment,long createdMs,String intent) {}
    public record Outcome(String scope,String trial,String subject,String outcomeSource,String observationId,
                          boolean result,Long occurredMs,long watermarkMs,String evidence,long acceptedMs) {}
    public record Unit(boolean treatment,boolean validation,int scorePpm,long matureMs,Boolean result,
                       long opportunities,long reserved,long visible,long charged,long released,long costMicros,long pending) {}
}
