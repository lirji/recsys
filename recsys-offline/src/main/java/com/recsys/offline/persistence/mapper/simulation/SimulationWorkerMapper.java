package com.recsys.offline.persistence.mapper.simulation;

import org.apache.ibatis.annotations.Param;

/** 独立模拟库，领取与提交分别持有短事务，离线计算不持有数据库连接。 */
public interface SimulationWorkerMapper {
    record Source(String scope,String snapshotId,long advertiserId,byte[] manifest,String manifestSha,
                  String payloadSha,long expiresMs,byte[] payload) {}
    record Claim(String scope,long advertiserId,String runId,String snapshotId,String payloadSha,
                 byte[] frozen,String frozenSha,long fence,int attempt) {}
    record Completion(Claim task,String state,String reason,byte[] result,String resultSha) {}
    boolean permitted(@Param("scope") String scope,@Param("role") String role);
    String digest(@Param("scope") String scope,@Param("id") String id);
    int publish(Source row);
    int store(Source row);
    int stale(@Param("scope") String scope);
    Claim claim(@Param("scope") String scope);
    /** 包装字节列，避免数组型 Mapper 返回值被解释为多行。 */
    record Trajectory(byte[] payload) {}
    Trajectory payload(Claim row);
    boolean held(Claim row);
    int finish(Completion row);
}
