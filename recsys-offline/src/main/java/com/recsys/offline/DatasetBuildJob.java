package com.recsys.offline;

import com.recsys.common.embedding.VectorRevision;
import com.recsys.embedding.EmbeddingProperties;
import com.recsys.embedding.LocalBgeEmbeddingClient;
import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.persistence.mapper.jobs.DatasetBuildMapper;
import com.recsys.offline.persistence.mapper.jobs.JobRunMapper;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.file.Path;
import java.util.Set;

import static com.recsys.offline.ReleaseAuditPlan.require;

/** 专用 CLI。只接受固定目录里的计划，不允许经旧 DAG 或控制台触发构建。 */
@org.springframework.boot.context.properties.EnableConfigurationProperties(EmbeddingProperties.class)
public final class DatasetBuildJob implements OfflineJob {
    static final String NAME = "dataset-build";
    private static final Set<String> OPTIONS = Set.of("job", "action", "plan-sha256", "expected-version", "run-id");
    private final Environment env;
    private LocalBgeEmbeddingClient encoder;

    /** 只接入本地会话，核验旧计划和取消命令不依赖模型可用。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void bindLocal(LocalBgeEmbeddingClient client, EmbeddingProperties properties) {
        if (properties.getLocal().getQueryInstruction().isEmpty()) encoder = client;
    }

    public DatasetBuildJob(Environment env) { this.env = env; }
    @Override public String name() { return NAME; }

    /** 默认预检文件与已发布库头。显式登记后才可领取运行，取消不依赖训练数据仍然可读。 */
    @Override public void run(ApplicationArguments args) throws Exception {
        require(args.getNonOptionArgs().isEmpty() && OPTIONS.containsAll(args.getOptionNames()));
        String action = JobArguments.text(args, "action", "VALIDATE");
        require(Set.of("VALIDATE", "REGISTER", "RUN", "RESUME", "CANCEL", "EXPORT", "PIPELINE_CHECK", "PIPELINE_REGISTER_RUN").contains(action));
        boolean control = action.equals("RESUME") || action.equals("CANCEL");
        require(control == args.containsOption("expected-version") && control == args.containsOption("run-id"));
        long version = JobArguments.longInteger(args, "expected-version", 0);
        require(!control || version > 0);
        String id = JobArguments.text(args, "plan-sha256", "");
        var directory = Path.of(env.getProperty("JOBS_PLAN_DIR", ""));
        require(directory.normalize().equals(directory));
        if (action.startsWith("PIPELINE_")) {
            var pipeline = DatasetPipeline.read(directory, id, env.getProperty("JOBS_SCOPE", ""));
            if (action.equals("PIPELINE_REGISTER_RUN")) {
                pipeline.run(id, this, database(), true, "cli");
            } else {
                pipeline.checkProjection(featurePlan());
            }
            LoggerFactory.getLogger(DatasetBuildJob.class).info("冻结管线完成 action={} preset={} pipeline={}",
                    action, pipeline.preset(), id);
            return;
        }
        var plan = DatasetBuildPlan.read(directory, id, env.getProperty("JOBS_SCOPE", ""));
        // 增量修订仅应用于待验投影，不能把未修订的冻结样本当成增量训练文件导出。
        require(!action.equals("EXPORT") || (plan.samples() && !plan.incremental()));
        require(!plan.incremental() || !action.equals("RUN"));
        var log = LoggerFactory.getLogger(DatasetBuildJob.class);
        if (action.equals("VALIDATE") && !plan.quality()) {
            JobRunService.validate(work(plan, id, null).steps());
            log.info("冻结数据核验计划预检通过 plan={}", id);
            return;
        }
        var db = database();
        if (action.equals("VALIDATE")) {
            JobRunService.validate(work(plan, id, db).steps());
            log.info("质量计划预检通过 plan={}", id);
            return;
        }
        var service = new JobRunService(db, 180);
        var output = db.sql.getMapper(DatasetBuildMapper.class);
        if (action.equals("REGISTER")) {
            var prepared = work(plan, id, db);
            JobRunService.validate(prepared.steps());
            service.register(prepared.plan());
            log.info("冻结数据核验计划已登记 plan={}", id);
            return;
        }
        // 取消只使用已签入文件和运行账的身份。执行时还会在领取事务内逐字段核对输入摘要。
        var registered = db.sql.getMapper(JobRunMapper.class).plan(id);
        require(registered != null && registered.planId().equals(id) && registered.scope().equals(plan.scope())
                && registered.pipeline().equals(plan.pipeline()) && registered.datasetId().equals(plan.datasetId())
                && registered.businessWindow() == plan.businessWindow() && registered.revision() == plan.revision());
        if (!plan.indexes()) require(plan.key(id).equals(registered));
        if (action.equals("EXPORT")) {
            var receipt = output.receipt(id, plan.pipeline());
            require(receipt != null);
            var parts = db.sql.getMapper(JobRunMapper.class).checkpoints(receipt.runId());
            var result = DatasetSampleExport.write(Path.of(env.getProperty("JOBS_SAMPLE_DIR", "")),
                    plan, id, receipt.manifestSha(), parts);
            log.info("训练样本导出完成 plan={} manifest={} single={} multi={}", id, receipt.manifestSha(),
                    result.single(), result.multi());
            return;
        }
        if (control) {
            var runId = output.runId(id);
            require(runId != null && runId.toString().equals(JobArguments.text(args, "run-id", "")));
        }
        JobRunService.Result result;
        if (action.equals("CANCEL")) {
            result = service.cancel(id, version);
        } else {
            result = service.execute(work(plan, id, db),
                    action.equals("RESUME"), version, "cli");
        }
        log.info("冻结数据核验 plan={} run={} state={} version={}", id, result.runId(), result.state(), result.version());
    }

    /** 未绑定特定样本计划时保持原构建行为，调度参数不能选择 Redis 目标。 */
    String featurePlan() { return env.getProperty("JOBS_FEATURE_PLAN_SHA256", ""); }

    /** 仅在完成运行与全部分片验证后调用。 */
    void project(JobDatabase db, DatasetBuildPlan plan, DatasetBuildWork work,
                   DatasetBuildMapper.Receipt receipt, java.util.List<JobRunMapper.Part> parts,
                   LeasePartExecutor reader) throws Exception {
        require(plan.samples() && work.plan().planId().equals(featurePlan()));
        new FeatureProjection(db, env).stage(plan, work, receipt, parts, reader);
    }

    private JobDatabase database() throws Exception {
        return JobDatabase.connect(env.getProperty("JOBS_JDBC_URL"), env.getProperty("JOBS_DB_USER"),
                env.getProperty("JOBS_DB_PASSWORD"));
    }

    /** 调度中心只能提交与本机授权一致的固定摘要，且不享有登记权。 */
    void scheduled(String id, String trigger) throws Exception {
        require(id != null && id.matches("[0-9a-f]{64}") && id.equals(env.getProperty("JOBS_PIPELINE_SHA256")));
        var directory = Path.of(env.getProperty("JOBS_PLAN_DIR", ""));
        require(directory.normalize().equals(directory));
        var pipeline = DatasetPipeline.read(directory, id, env.getProperty("JOBS_SCOPE", ""));
        pipeline.run(id, this, database(), false, trigger);
    }

    /** 训练连接与运行账独立，强制 JDBC 只读，并限定单次查询的网络等待时间。 */
    DatasetBuildWork work(DatasetBuildPlan plan, String id, JobDatabase db) throws Exception {
        var output = db == null ? null : db.sql.getMapper(DatasetBuildMapper.class);
        String url = env.getProperty("DATASET_JDBC_URL", "");
        String user = env.getProperty("DATASET_DB_USER", "");
        String password = env.getProperty("DATASET_DB_PASSWORD", "");
        require(url.startsWith("jdbc:postgresql://") && !user.isBlank() && !password.isBlank());
        var data = new DriverManagerDataSource(url, user, password);
        var properties = new java.util.Properties();
        properties.setProperty("readOnly", "true");
        properties.setProperty("readOnlyMode", "always");
        properties.setProperty("socketTimeout", "60");
        data.setConnectionProperties(properties);
        var files = new DatasetPreflightJob(env.getProperty("recsys.offline.movielens-path", "./data/ml-latest-small"));
        var snapshot = files.snapshot(plan.cutoff());
        if (!plan.datasetId().equals(snapshot.summary().digest())) throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID);
        var source = new DatasetCheckSource(data, snapshot, plan.cutoff());
        DatasetArtifact artifact = null;
        String dictionary = null;
        if (plan.vectors()) {
            require(encoder != null && encoder.isReady() && encoder.localOnly() && encoder.dimension() == 768
                    && encoder.indexSpace() != null && !encoder.indexSpace().isBlank());
            var revision = VectorRevision.of(plan.scope(), plan.datasetId(), plan.cutoff(), encoder);
            require(revision.version().equals(plan.vectorVersion()));
            var store = new VectorPartStore(Path.of(env.getProperty("JOBS_VECTOR_DIR", "")), id);
            artifact = new DatasetVectorBuild(new DatasetVectorParts(snapshot, plan.cutoff()), encoder, store, revision.version());
        } else if (plan.cf()) {
            var store = new CfPartStore(Path.of(env.getProperty("JOBS_CF_DIR", "")), id);
            artifact = new DatasetCfBuild(new DatasetCfParts(snapshot, plan.cutoff()), store);
        } else if (plan.indexes()) {
            var store = new IndexPartStore(Path.of(env.getProperty("JOBS_INDEX_DIR", "")), id);
            var idf = new DatasetIdfParts(snapshot, source.dictionary());
            dictionary = idf.pin();
            artifact = new DatasetIndexBuild(new DatasetSwingParts(snapshot, plan.cutoff()),
                    new DatasetHotParts(snapshot, plan.cutoff()), idf, store);
        } else if (plan.quality()) {
            artifact = new DatasetQualityCheck(plan, snapshot, db, env);
        } else if (plan.samples()) {
            var timeline = new DatasetTimeline(snapshot, plan.cutoff(), plan.dimensions());
            artifact = new DatasetSampleBuild(Path.of(env.getProperty("JOBS_SAMPLE_DIR", "")), id,
                    timeline, plan.dimensions());
        }
        return new DatasetBuildWork(plan.key(id, dictionary), source, output, artifact);
    }
}
