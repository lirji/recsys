package com.recsys.offline;

import com.recsys.offline.ReleaseQuality.Evidence;
import com.recsys.offline.persistence.mapper.jobs.JobRunMapper;
import com.recsys.offline.persistence.mapper.jobs.JobRunMapper.Part;
import com.recsys.offline.persistence.mapper.jobs.JobRunMapper.Plan;
import com.recsys.offline.persistence.mapper.jobs.JobRunMapper.Step;
import com.recsys.offline.persistence.mapper.jobs.ReleaseQualityMapper;
import com.recsys.offline.persistence.mapper.jobs.ReleaseQualityMapper.Metric;
import com.recsys.offline.persistence.mapper.jobs.ReleaseQualityMapper.Report;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static com.recsys.offline.ReleaseAuditPlan.require;

/** 一次只读巡检的五类独立事实源。没有数据的步骤照实记录，未完成计算的尝试不得发布。 */
final class ReleaseAuditWork implements JobRunService.Work {
    static final List<Step> STEPS = List.of(new Step("DATASET",1),new Step("FEATURES",1),
            new Step("VECTORS",1),new Step("RECALL",1),new Step("RUNTIME",1));
    private final String id;
    private final ReleaseAuditPlan audit;
    private final ReleaseQualityMapper out;
    private final JobRunMapper jobs;
    private final ReleaseChecks checks;

    ReleaseAuditWork(String id, ReleaseAuditPlan audit, JobDatabase db, ReleaseChecks checks) {
        this.id = id;
        this.audit = audit;
        this.out = db.sql.getMapper(ReleaseQualityMapper.class);
        this.jobs = db.sql.getMapper(JobRunMapper.class);
        this.checks = checks;
    }

    @Override public Plan plan() { return audit.key(id); }
    @Override public List<Step> steps() { return STEPS; }

    /** 分区只保存计数和时间，不允许在检查点中持久化原始特征。 */
    @Override public String compute(String step,int part) throws Exception {
        return ReleaseAuditPlan.JSON.writeValueAsString(checks.read(step,jobs.epoch()));
    }

    /** 重放时重新评估数据年龄。发布结果、告警变更和尝试完成共用同一次提交。 */
    @Override public void publish(UUID runId, List<Part> parts, long now) {
        require(parts.size()==STEPS.size());
        List<Metric> metrics = new ArrayList<>();
        for (int i=0; i<parts.size(); i++) {
            Part p = parts.get(i);
            try {
                Evidence e = ReleaseAuditPlan.JSON.readValue(p.payload(),Evidence.class);
                require(p.step().equals(STEPS.get(i).step()) && p.part()==0 && p.step().equals(e.source()));
                metrics.addAll(ReleaseQuality.evaluate(e,audit.businessWindow(),now));
            } catch (IOException failure) {
                throw new IllegalStateException(failure);
            }
        }
        var report = new Report(runId,audit.scope(),audit.target(),audit.policy(),audit.businessWindow(),audit.revision(),
                audit.featureRelease(),audit.featureSha(),audit.vectorVersion(),audit.recallVersion(),
                audit.rankSha(),audit.runtimeSha(),metrics.size());
        require(out.report(report)==1 && out.metrics(runId,metrics)==metrics.size());
        out.advance(runId);
        out.notifyChanges(runId);
    }
}
