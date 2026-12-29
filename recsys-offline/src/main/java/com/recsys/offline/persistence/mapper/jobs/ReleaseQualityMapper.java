package com.recsys.offline.persistence.mapper.jobs;

import org.apache.ibatis.annotations.Param;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/** 只能由运行账最终事务写入的质量结论及告警投影。 */
public interface ReleaseQualityMapper {
    record Report(UUID runId, String scope, String target, String policy, long businessWindow, int revision,
                  String featureRelease, String featureSha, String vectorVersion, String recallVersion,
                  String rankSha, String runtimeSha, int expected) {}
    record Metric(String metric, String strategy, String source, long observedAt, long validUntil, long numerator,
                  long denominator, String direction, BigDecimal threshold, boolean required, String status) {}
    record Gate(boolean baseReady, List<String> blocked) {}

    int report(Report report);
    int metrics(@Param("id") UUID runId, @Param("rows") List<Metric> rows);
    int advance(UUID runId);
    int notifyChanges(UUID runId);
    int expire(String scope);
    boolean baseReady(UUID runId);
    List<String> blocked(UUID runId);
}
