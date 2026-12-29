package com.recsys.advertiser.persistence.mapper.simulation;

import java.util.List;
import org.apache.ibatis.annotations.Param;

/** 控制面仅能读取元数据和聚合结果。授予的列权限不包含原始轨迹和完成结果写入。 */
public interface SimulationMapper {
    record Owner(String scope,long advertiserId) {}
    record Source(long seq,String snapshotId,String payloadSha,String manifestSha,byte[] manifest,long expiresMs) {}
    record Recorded(String actorSha,String intent,String commandId,String action,String runId,String state) {}
    record Task(long seq,String runId,String snapshotId,String state,int attempt,String reason,long createdMs,
                long updatedMs,boolean expired,String payloadSha,byte[] frozen,String frozenSha,byte[] manifest,
                String manifestSha,byte[] result,String resultSha) {}
    record Start(Owner account,String runId,String snapshotId,String payloadSha,byte[] frozen,String frozenSha) {}
    record Audit(Owner account,String actorSha,String commandId,String intent,String action,String runId) {}

    boolean permitted(@Param("scope") String scope);
    String lock(Owner row);
    List<Source> sources(@Param("k") Owner owner,@Param("key") String id,@Param("cursor") long cursor,@Param("limit") int limit);
    Recorded command(@Param("k") Owner owner,@Param("id") String id);
    List<Task> runs(@Param("k") Owner owner,@Param("key") String id,@Param("cursor") long cursor,@Param("limit") int limit);
    int enqueue(Start row);
    int cancel(@Param("k") Owner owner,@Param("id") String id);
    int audit(Audit row);
}
