package com.recsys.offline.persistence.mapper.jobs;

import org.apache.ibatis.annotations.Param;

import java.util.UUID;

/** 命令投递表与业务运行分开。领取、回执各占一个短事务。 */
public interface JobCommandMapper {
    record Command(String scope, UUID commandId, String planId, UUID requestedRun, long expectedVersion,
                   String action, UUID token, boolean reclaimed) {}
    record Observation(UUID runId,String state,long version,boolean active,boolean started) {}

    Command claim(@Param("scope") String scope,@Param("token") UUID token,@Param("control") boolean control);
    Observation observed(Command command);
    int finish(@Param("c") Command command,@Param("state") String state,@Param("id") UUID resultRun,
               @Param("reason") String reason);
}
