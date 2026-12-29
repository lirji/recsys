package com.recsys.advertiser.persistence.mapper.primary;

import org.apache.ibatis.annotations.Param;
import java.util.List;

/** 同广告主事务内落配置和待发布字节，主键全部带物理路由值。 */
public interface CampaignMapper {
    record Key(String scopeCode,long advertiserId) {}
    record Fact(long objectId,long revision,byte[] specBytes) {}
    record Edit(String scopeCode,long advertiserId,long objectId,long parentId,long adVersion,String state,
                long revision,byte[] specBytes,long expected) {}
    record Record(String scopeCode,long advertiserId,String commandId,int shardId,String actorSha,String intentSha,
                  long generation,String objectKind,long objectId,long revision,String snapshotSha,byte[] snapshotBytes,
                  String phase) {}
    record Pending(long advertiserId,String commandId) {}
    List<Fact> plans(Key row);
    List<Fact> groups(Key row);
    List<Fact> ads(Key row);
    int addPlan(Edit row);
    int setPlan(Edit row);
    int addGroup(Edit row);
    int setGroup(Edit row);
    int addAd(Edit row);
    int setAd(Edit row);
    Record latest(Key row);
    Record get(@Param("k") Key k,@Param("id") String id);
    int record(Record row);
    int confirm(Record row);
    int touch(Record row);
    List<Pending> pending(@Param("scope") String scope,@Param("limit") int limit);
}
