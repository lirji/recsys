package com.recsys.offline.persistence.mapper.jobs;

import org.apache.ibatis.annotations.Param;

import java.util.List;
import java.util.UUID;

/** 运行账所有变更均经同一个短事务会话。重放检查只使用数据库时间。 */
public interface JobRunMapper {
    record Plan(String planId, String scope, String pipeline, long businessWindow, String datasetId,
                String inputDigest, int revision) {}
    record Run(UUID runId, String state, long version, long fence, boolean leased) {}
    record Lease(UUID runId, long fence, UUID ownerId, int seconds) {}
    record Step(String step, int parts) {}
    record Part(String step, int part, String payload, String digest) {}

    int register(Plan plan);
    Plan plan(String planId);
    int create(@Param("runId") UUID id, @Param("planId") String plan);
    Run lock(String planId);
    int claim(Lease lease);
    int attempt(@Param("lease") Lease lease, @Param("trigger") String trigger, @Param("trace") String trace);
    int expire(UUID runId);
    int expand(@Param("runId") UUID id, @Param("steps") List<Step> steps);
    int reset(UUID runId);
    int renew(Lease lease);
    int beginPart(@Param("runId") UUID id, @Param("step") String step, @Param("part") int part);
    int save(@Param("lease") Lease lease, @Param("p") Part part);
    int advance(@Param("runId") UUID id, @Param("p") Part part);
    List<Part> checkpoints(UUID runId);
    int remaining(UUID runId);
    int haltSteps(@Param("runId") UUID id, @Param("state") String state);
    int finishAttempt(@Param("runId") UUID id, @Param("fence") long fence, @Param("state") String state,
                      @Param("code") String code);
    int finish(@Param("lease") Lease lease, @Param("state") String state, @Param("code") String code);
    int cancel(@Param("runId") UUID id, @Param("version") long version);
    long epoch();
}
