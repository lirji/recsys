package com.recsys.console.persistence.mapper.jobs;

import com.fasterxml.jackson.annotation.JsonIgnore;
import org.apache.ibatis.annotations.Param;

import java.util.List;
import java.util.UUID;

/** 仅访问离线域授予的视图和命令入口，禁止在控制台连接中加载执行端 Mapper。 */
public interface ConsoleJobMapper {
    interface Row { String pageKey(); long position(); }
    record Query(String scope,String actor,String pipeline,String state,Long window,long until,Long position,String key,int size) {}
    record Job(String planId,String pipeline,String datasetId,String window,String inputDigest,String revision,
               String runId,String state,String version,String createdAt,String finishedAt,String failureCode,
               String fence,String leaseUntil,boolean expired,Boolean baseReady,String blocked,
               String featureRelease,String featureSha,String rankSha,String recordedAt,
               @JsonIgnore long position) implements Row {
        public String pageKey() { return runId; }
    }
    record Plan(String planId,String pipeline,String datasetId,String window,String inputDigest,String revision,
                String runId,String state,String version,String createdAt,boolean validated,@JsonIgnore long position) implements Row {
        public String pageKey() { return planId; }
    }
    record Step(String step,String parts,String committed,String state,String checkpointRef,String updatedAt) {}
    record Attempt(String fence,String triggerRef,String traceId,String state,String failureCode,String startedAt,String finishedAt) {}
    record Metric(String target,String policy,String metric,String strategy,String source,String observedAt,String validUntil,
                  String numerator,String denominator,String direction,String threshold,boolean required,
                  String status,String currentStatus,Boolean alarm,String transition) {}
    record Request(String scope,UUID id,String actor,String action,String planId,UUID runId,long version,String fingerprint) {}
    record Receipt(String commandId,String resourceId,String action,String state,String version,String updatedAt,
                   String resultRef,String reasonCode,@JsonIgnore String actor,@JsonIgnore String fingerprint,
                   @JsonIgnore long position) implements Row {
        public String pageKey() { return commandId; }
    }

    long now();
    List<Job> runs(Query query);
    List<Plan> plans(Query query);
    Plan plan(@Param("scope") String scope,@Param("pin") String pin,@Param("actor") String actor);
    Job job(@Param("scope") String scope,@Param("id") UUID id);
    List<Step> steps(@Param("scope") String scope,@Param("id") UUID id);
    List<Attempt> attempts(@Param("scope") String scope,@Param("id") UUID id);
    List<Metric> metrics(@Param("scope") String scope,@Param("id") UUID id);
    int submit(Request intent);
    Receipt receipt(@Param("scope") String scope,@Param("id") UUID id);
    List<Receipt> receipts(@Param("q") Query q,@Param("actor") String actor);
    int audit(@Param("scope") String scope,@Param("actor") String actor,
              @Param("op") String operation,@Param("resource") String resource);
}
