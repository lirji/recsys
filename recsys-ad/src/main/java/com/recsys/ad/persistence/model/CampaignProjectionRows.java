package com.recsys.ad.persistence.model;

/** 签发时同时核对权威广告投影与完整计划版本。 */
public final class CampaignProjectionRows {
    private CampaignProjectionRows() {}
    public record Book(String scope,long advertiserId,long generation,String sourceId,String commandId,
                       String digest,byte[] payload,long appliedMs) {}
    public record AdVersion(long adId,String sourceId,long aggregateVersion,String digest,byte[] payload,
                            Long itemId,boolean deleted) {}
    public record Bucket(String scope,long advertiserId,int dayId,int tier,long resourceId,long held,long charged,
                         long limitMicros,long generation) {}
}
