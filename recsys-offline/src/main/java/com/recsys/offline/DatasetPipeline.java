package com.recsys.offline;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.persistence.mapper.jobs.JobRunMapper;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.recsys.offline.ReleaseAuditPlan.require;

/** 只编排独立构建入口允许的冻结计划，不能借用旧 DAG 的在线写入能力。 */
record DatasetPipeline(String preset, List<Node> nodes) {
    private record Manifest(int schemaVersion, String preset, List<String> plans) {}
    record Node(String id, DatasetBuildPlan plan) {}

    // 索引计划同时产出 SWING、HOT、IDF，质量检查引用其中的 HOT。
    private static final Map<String, List<String>> ORDER = Map.of(
            "ranking", List.of("DATASET_CHECK", "SAMPLE_BUILD"),
            "recall", List.of("DATASET_CHECK", "VECTOR_BUILD", "CF_BUILD", "INDEX_BUILD"),
            "quality", List.of("DATASET_CHECK", "VECTOR_BUILD", "INDEX_BUILD", "QUALITY_CHECK"),
            "full", List.of("DATASET_CHECK", "VECTOR_BUILD", "CF_BUILD", "INDEX_BUILD", "SAMPLE_BUILD", "QUALITY_CHECK"));

    /** 首次登记前检查整张清单，避免错误末节点留下已执行的前缀。 */
    static DatasetPipeline read(Path directory, String id, String scope) {
        try {
            var manifest = ReleaseAuditPlan.JSON.readValue(ReleaseAuditPlan.bytes(directory, id), Manifest.class);
            var order = ORDER.get(manifest.preset());
            require(manifest.schemaVersion() == 1 && order != null && order.size() == manifest.plans().size());
            var nodes = new ArrayList<Node>();
            for (String pin : manifest.plans()) {
                var plan = DatasetBuildPlan.read(directory, pin, scope);
                require(order.get(nodes.size()).equals(plan.pipeline()));
                if (!nodes.isEmpty()) {
                    var source = nodes.getFirst().plan();
                    require(source.datasetId().equals(plan.datasetId()) && source.cutoff() == plan.cutoff()
                            && source.businessWindow() == plan.businessWindow());
                }
                if (plan.quality()) {
                    require(plan.vectorPlan().equals(manifest.plans().get(order.indexOf("VECTOR_BUILD")))
                            && plan.indexPlan().equals(manifest.plans().get(order.indexOf("INDEX_BUILD"))));
                }
                nodes.add(new Node(pin, plan));
            }
            return new DatasetPipeline(manifest.preset(), List.copyOf(nodes));
        } catch (Exception failure) {
            throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT, failure);
        }
    }

    /** 只允许本机绑定清单中明确列出的样本计划，预检与执行沿用同一规则。 */
    void checkProjection(String projection) {
        // 增量计划必须实际执行投影，避免只完成样本节点就被当作回填成功。
        require(nodes.stream().noneMatch(n -> n.plan().incremental() && !n.id().equals(projection)));
        require(projection.isEmpty() || nodes.stream().anyMatch(n -> n.plan().samples() && n.id().equals(projection)));
    }

    /** 逐节点登记并执行。失败或取消必须由原控制协议处理，重放不自动接管。 */
    void run(String id, DatasetBuildJob job, JobDatabase db, boolean register, String trigger) throws Exception {
        String projection = job.featurePlan();
        checkProjection(projection);
        var service = new JobRunService(db, 180);
        var mapper = db.sql.getMapper(JobRunMapper.class);
        if (!register) {
            // 缺少任一授权计划时，禁止先启动已登记的前缀。领取时还会比较完整输入身份。
            for (var node : nodes) require(mapper.plan(node.id()) != null);
        }
        var log = LoggerFactory.getLogger(DatasetPipeline.class);
        for (var node : nodes) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            var work = job.work(node.plan(), node.id(), db);
            JobRunService.validate(work.steps());
            if (register) service.register(work.plan());
            var result = service.execute(work, false, 0, trigger);
            require("SUCCEEDED".equals(result.state()));
            var receipt = work.output().receipt(node.id(), node.plan().pipeline());
            require(receipt != null && result.runId().equals(receipt.runId()));
            // 终态回读没有写租约，仍限制每片耗时，避免调度线程无限等待文件系统。
            try (var reader = new LeasePartExecutor(180, Duration.ofMinutes(10), () -> {})) {
                var replay = reader.execute(() -> job.work(node.plan(), node.id(), db));
                require(work.plan().equals(replay.plan()));
                var parts = mapper.checkpoints(result.runId());
                verify(reader, replay, parts, receipt.manifestSha());
                if (node.id().equals(projection)) {
                    job.project(db, node.plan(), replay, receipt, parts, reader);
                }
            }
            log.info("冻结管线节点完成 pipeline={} preset={} plan={} run={} manifest={}",
                    id, preset, node.id(), result.runId(), receipt.manifestSha());
        }
    }

    /** RUN 可直接返回历史成功。按依赖顺序恢复，避免已完成的运行掩盖丢片或篡改。 */
    private static void verify(LeasePartExecutor reader, DatasetBuildWork replay,
                               List<JobRunMapper.Part> saved, String manifest) throws Exception {
        require(manifest.equals(DatasetBuildWork.manifest(saved)));
        int cursor = 0;
        for (var step : replay.steps()) {
            for (int i = 0; i < step.parts(); i++) {
                require(cursor < saved.size());
                var part = saved.get(cursor++);
                require(part.equals(JobRunService.signed(replay.plan(), step.step(), i, part.payload())));
                reader.execute(() -> {
                    replay.verifySaved(part);
                    return null;
                });
            }
        }
        require(cursor == saved.size());
    }
}
