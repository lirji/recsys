package com.recsys.offline;

import com.recsys.common.feature.FeatureSchema;
import java.util.*;

/** 对单个实体在决策时刻的黄金样本逐列核对，跨代删除记录由调用方独立于回切快照提供。 */
public final class FeatureParityJob {
    private FeatureParityJob() {}

    public record Revision(String code, long eventMs, long availableMs, long revision, double value) {}
    public record Cell(double value, boolean missing) {}
    public record Sample(long decisionMs, List<Revision> history, List<Long> deletions, Map<String,Cell> online) {}
    public record Report(long samples, Map<String,Long> mismatches) {
        public boolean passed() { return samples>0 && mismatches.isEmpty(); }
    }

    record Golden(String scope,String datasetId,String featureRelease,String featureSha,
                  FeatureSchema schema,List<Sample> samples) {}

    /** 只接受计划按摘要锁定的同代样本。源快照可含晚到事件，决策时刻不能越过冻结截点。 */
    static Report verify(java.nio.file.Path directory,ReleaseAuditPlan plan) throws Exception {
        var batch=ReleaseAuditPlan.JSON.readValue(ReleaseAuditPlan.bytes(directory,plan.paritySha()),Golden.class);
        ReleaseAuditPlan.require(plan.scope().equals(batch.scope()) && plan.datasetId().equals(batch.datasetId())
                && plan.featureRelease().equals(batch.featureRelease()) && plan.featureSha().equals(batch.featureSha())
                && !batch.samples().isEmpty() && batch.samples().stream().allMatch(s ->
                    s.decisionMs()<=Math.multiplyExact(plan.cutoff(),1000L) && s.deletions().stream().allMatch(t->t>=0)));
        return compare(batch.schema(),batch.samples());
    }

    /** 按事件时间取最新值，同一事件按修订号决胜；晚到的旧事件不能越过墓碑。 */
    public static Report compare(FeatureSchema schema, Iterable<Sample> samples) {
        long count = 0;
        var failures = new TreeMap<String,Long>();
        var codes = schema.fields().stream().map(FeatureSchema.Field::code).toList();
        for (Sample sample : samples) {
            long at = sample.decisionMs();
            if (at<0 || !sample.online().keySet().equals(Set.copyOf(codes)))
                throw new IllegalArgumentException("样本缺列或时点非法");
            long deleted = sample.deletions().stream().filter(t -> t<=at).mapToLong(Long::longValue).max().orElse(-1);
            var latest = new HashMap<String,Revision>();
            var order = Comparator.comparingLong(Revision::eventMs).thenComparingLong(Revision::revision);
            var seen = new HashSet<List<?>>();
            for (var r : sample.history()) {
                if (!codes.contains(r.code()) || r.eventMs()<0 || r.availableMs()<r.eventMs() || r.revision()<0)
                    throw new IllegalArgumentException("修订格式非法");
                if (r.availableMs()>at || r.eventMs()<=deleted) continue;
                if (!seen.add(List.of(r.code(),r.eventMs(),r.revision())))
                    throw new IllegalArgumentException("重复修订");
                latest.merge(r.code(),r,java.util.function.BinaryOperator.maxBy(order));
            }
            for (var f : schema.fields()) {
                var r = latest.get(f.code());
                var actual = sample.online().get(f.code());
                boolean missing = r==null || at-r.eventMs()>=f.windowMs() || at-r.availableMs()>=f.ttlMs();
                double expected = missing ? f.fallback() : r.value();
                if (actual.missing()!=missing || !f.accepts(actual.value()) || !f.accepts(expected)
                        || Math.abs(actual.value()-expected)>f.tolerance())
                    failures.merge(f.code(),1L,Long::sum);
            }
            count++;
        }
        return new Report(count,Map.copyOf(failures));
    }
}
