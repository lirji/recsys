package com.recsys.offline;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.persistence.mapper.jobs.DatasetBuildMapper;
import com.recsys.offline.persistence.mapper.jobs.JobRunMapper;
import com.recsys.offline.persistence.mapper.jobs.JobRunMapper.Part;
import com.recsys.offline.persistence.mapper.jobs.JobRunMapper.Step;
import org.springframework.core.env.Environment;

import java.nio.file.Path;
import java.util.List;

/** 只读冻结产物，不能借巡检重新推理、修补热榜或更新任何线上指针。 */
final class DatasetQualityCheck implements DatasetArtifact {
    private static final String STEP = "QUALITY";
    private record Input(DatasetBuildPlan plan, String sha, List<Part> checkpoints) {
        List<Part> parts(String name) {
            return checkpoints.stream().filter(p -> name.equals(p.step())).toList();
        }
    }
    private record Metric(int schema, String metric, long numerator, long denominator, String sourceSha, int rows) {}

    private final Input vectors, indexes;
    private final DatasetVectorParts expectedVectors;
    private final DatasetHotParts expectedHot;
    private final VectorPartStore vectorFiles;
    private final IndexPartStore indexFiles;
    private final long movies, users;

    DatasetQualityCheck(DatasetBuildPlan plan, DatasetPreflightJob.Snapshot snapshot, JobDatabase db,
                        Environment env) throws Exception {
        Path plans = Path.of(env.getProperty("JOBS_PLAN_DIR", ""));
        vectors = input(plan, plans, db, plan.vectorPlan(), "VECTOR_BUILD");
        indexes = input(plan, plans, db, plan.indexPlan(), "INDEX_BUILD");
        expectedVectors = new DatasetVectorParts(snapshot, plan.cutoff());
        expectedHot = new DatasetHotParts(snapshot, plan.cutoff());
        movies = snapshot.movies().size();
        users = snapshot.ratings().stream().mapToLong(r -> r.userId()).distinct().count();
        vectorFiles = new VectorPartStore(Path.of(env.getProperty("JOBS_VECTOR_DIR", "")), plan.vectorPlan());
        indexFiles = new IndexPartStore(Path.of(env.getProperty("JOBS_INDEX_DIR", "")), plan.indexPlan());
    }

    /** 登记和领取均核对上游范围、截点、计划与成功回执，拒绝只存在暂存文件的构建。 */
    private static Input input(DatasetBuildPlan plan, Path root, JobDatabase db, String id, String target) {
        var upstream = DatasetBuildPlan.read(root, id, plan.scope());
        check(target.equals(upstream.pipeline()) && upstream.datasetId().equals(plan.datasetId())
                && upstream.cutoff() == plan.cutoff() && upstream.businessWindow() <= plan.businessWindow());
        var mapper = db.sql.getMapper(JobRunMapper.class);
        var registered = mapper.plan(id);
        var receipt = db.sql.getMapper(DatasetBuildMapper.class).receipt(id, target);
        check(receipt != null && registered != null && target.equals(registered.pipeline())
                && registered.scope().equals(plan.scope()) && registered.datasetId().equals(plan.datasetId())
                && registered.businessWindow() == upstream.businessWindow() && registered.revision() == upstream.revision());
        if (upstream.vectors()) check(registered.equals(upstream.key(id)));
        var parts = mapper.checkpoints(receipt.runId());
        check(receipt.manifestSha().equals(DatasetBuildWork.manifest(parts)));
        for (var part : parts) {
            check(part.equals(JobRunService.signed(registered, part.step(), part.part(), part.payload())));
        }
        return new Input(upstream, receipt.manifestSha(), List.copyOf(parts));
    }

    @Override public List<Step> steps() { return List.of(new Step(STEP, 3)); }
    @Override public long rows() { return 3; }

    /** 用户覆盖率分母包括只有低分的活跃用户。热榜按预期应上榜物品计覆盖并逐项核对名次和分值。 */
    @Override public String compute(String step, int part) throws Exception {
        check(STEP.equals(step));
        var metric = switch (part) {
            case 0 -> vectorMetric(0, movies);
            case 1 -> vectorMetric(1, users);
            case 2 -> hotMetric();
            default -> throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
        };
        return ReleaseAuditPlan.JSON.writeValueAsString(metric);
    }

    @Override public void verify(Part part) throws Exception {
        check(compute(part.step(), part.part()).equals(part.payload()));
    }

    private Metric vectorMetric(int position, long total) throws Exception {
        var step = expectedVectors.steps().get(position);
        var inputs = vectors.parts(step.step());
        check(inputs.size() == step.parts());
        long count = 0;
        for (int i = 0; i < inputs.size(); i++) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            var checkpoint = inputs.get(i);
            var proof = ReleaseAuditPlan.JSON.readValue(checkpoint.payload(), DatasetVectorBuild.Evidence.class);
            var ids = expectedVectors.ids(step.step(), i);
            check(checkpoint.part() == i && proof.schema() == 2 && proof.rows() == ids.size()
                    && vectors.plan().vectorVersion().equals(proof.vectorVersion()));
            count += vectorFiles.read(step.step(), i, proof.partSha(), ids).size();
        }
        return new Metric(6, step.step(), count, total, vectors.sha(), 1);
    }

    private Metric hotMetric() throws Exception {
        var inputs = indexes.parts("HOT");
        check(inputs.size() == expectedHot.count());
        long count = 0;
        for (int i = 0; i < inputs.size(); i++) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            var checkpoint = inputs.get(i);
            var proof = ReleaseAuditPlan.JSON.readValue(checkpoint.payload(), DatasetIndexBuild.Evidence.class);
            var scores = indexFiles.hot(i, proof.partSha());
            check(checkpoint.part() == i && proof.schema() == 4 && proof.rows() == scores.size()
                    && scores.equals(expectedHot.page(i)));
            count += scores.size();
        }
        return new Metric(6, "HOT", count, expectedHot.rows(), indexes.sha(), 1);
    }

    private static void check(boolean valid) {
        if (!valid) throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID);
    }
}
