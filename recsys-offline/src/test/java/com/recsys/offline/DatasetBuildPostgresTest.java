package com.recsys.offline;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.xxl.job.core.context.XxlJobContext;
import com.recsys.common.constant.RedisKeys;
import com.recsys.common.embedding.VectorRevision;
import com.recsys.embedding.EmbeddingProperties;
import com.recsys.embedding.LocalBgeEmbeddingClient;
import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.persistence.mapper.dataset.DatasetMapper;
import com.recsys.persistence.spring.SpringSqlSessions;
import org.mybatis.spring.SqlSessionTemplate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.env.MockEnvironment;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 训练源与运行账分属两个独占数据库，验证 CLI 的检查点恢复、终态原子性和重复执行。 */
@Testcontainers
class DatasetBuildPostgresTest {
    @Container static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("dataset_source");
    @TempDir Path directory;
    private JdbcTemplate source;
    private JdbcTemplate ledger;
    private DatasetBuildJob job;
    private MockEnvironment environment;
    private String plan;
    private Path vectors;
    private Path cf;
    private Path indexes;
    private Path samples;

    private static DriverManagerDataSource database(String url) {
        return new DriverManagerDataSource(url, PG.getUsername(), PG.getPassword());
    }

    @BeforeAll static void isolateLedger() {
        new JdbcTemplate(database(PG.getJdbcUrl())).execute("CREATE DATABASE build_ledger");
    }

    @BeforeEach void prepare() {
        var training = database(PG.getJdbcUrl());
        var jobs = database(PG.getJdbcUrl().replace("/dataset_source", "/build_ledger"));
        source = new JdbcTemplate(training);
        ledger = new JdbcTemplate(jobs);
        source.execute("DROP SCHEMA IF EXISTS training_v1 CASCADE");
        ledger.execute("DROP SCHEMA IF EXISTS feature_source_v1,jobs_api_v1,jobs_v1 CASCADE");
        new ResourceDatabasePopulator(new ClassPathResource("db/dataset/V001__dataset.sql")).execute(training);
        new ResourceDatabasePopulator(new ClassPathResource("db/jobs/V001__job_run.sql"),
                new ClassPathResource("db/jobs/V002__quality.sql"),
                new ClassPathResource("db/jobs/V003__console_contract.sql"),
                new ClassPathResource("db/jobs/V004__build_output.sql"),
                new ClassPathResource("db/jobs/V005__vector_build.sql"),
                new ClassPathResource("db/jobs/V006__cf_build.sql"),
                new ClassPathResource("db/jobs/V007__index_build.sql"),
                new ClassPathResource("db/jobs/V008__sample_build.sql"),
                new ClassPathResource("db/jobs/V009__quality_check.sql"),
                new ClassPathResource("db/jobs/V010__feature_generation.sql"),
                new ClassPathResource("db/jobs/V011__feature_revision.sql")).execute(jobs);
    }

    /** 外部目录仅供读取，测试计划与小样本始终在临时目录中生成。 */
    private DatasetPreflightJob.Summary load(String scope, String external) throws Exception {
        return load(scope, external, "local");
    }

    private DatasetPreflightJob.Summary load(String scope, String external, String workerScope) throws Exception {
        var input = external == null ? Files.createDirectory(directory.resolve("input")) : Path.of(external);
        if (external == null) {
            Files.writeString(input.resolve("movies.csv"), "movieId,title,genres\n7,PrivateTitle,Drama\n3,Other,Comedy\n");
            Files.writeString(input.resolve("ratings.csv"), "userId,movieId,rating,timestamp\n"
                    + "2,7,4.5,2000\n1,3,2,1900\n2,3,3,1950\n");
        }
        var files = new DatasetPreflightJob(input.toString());
        long cutoff = files.inspect(253402300799L).end();
        var summary = files.inspect(cutoff);
        new DatasetImportJob(files, PG.getJdbcUrl(), PG.getUsername(), PG.getPassword())
                .run(new DefaultApplicationArguments("--cutoff-seconds=" + cutoff, "--dataset-id=" + summary.digest()));
        byte[] bytes = ReleaseAuditPlan.JSON.writeValueAsBytes(java.util.Map.of(
                "schemaVersion", 1, "pipeline", "DATASET_CHECK", "scope", scope,
                "businessWindow", cutoff, "cutoff", cutoff, "datasetId", summary.digest(), "revision", 1));
        plan = JobRunService.hash(bytes);
        Files.write(directory.resolve(plan + ".json"), bytes);
        vectors = Files.createDirectory(directory.resolve("vectors")).toRealPath();
        cf = Files.createDirectory(directory.resolve("cf")).toRealPath();
        indexes = Files.createDirectory(directory.resolve("indexes")).toRealPath();
        samples = Files.createDirectory(directory.resolve("samples")).toRealPath();
        environment = new MockEnvironment()
                .withProperty("JOBS_SAMPLE_DIR", samples.toString())
                .withProperty("JOBS_INDEX_DIR", indexes.toString())
                .withProperty("JOBS_CF_DIR", cf.toString())
                .withProperty("JOBS_VECTOR_DIR", vectors.toString())
                .withProperty("JOBS_SCOPE", workerScope).withProperty("JOBS_PLAN_DIR", directory.toString())
                .withProperty("JOBS_JDBC_URL", PG.getJdbcUrl().replace("/dataset_source", "/build_ledger"))
                .withProperty("JOBS_DB_USER", PG.getUsername()).withProperty("JOBS_DB_PASSWORD", PG.getPassword())
                .withProperty("DATASET_JDBC_URL", PG.getJdbcUrl()).withProperty("DATASET_DB_USER", PG.getUsername())
                .withProperty("DATASET_DB_PASSWORD", PG.getPassword())
                .withProperty("recsys.offline.movielens-path", input.toString());
        job = new DatasetBuildJob(environment);
        return summary;
    }

    private void invoke(String action, String... extra) throws Exception {
        var args = new ArrayList<>(List.of("--job=dataset-build", "--action=" + action, "--plan-sha256=" + plan));
        args.addAll(List.of(extra));
        job.run(new DefaultApplicationArguments(args.toArray(String[]::new)));
    }

    private int number(String sql) {
        return ledger.queryForObject(sql, Integer.class);
    }

    @Test void replaysOneManifestForTheFrozenVersion() throws Exception {
        var data = load("local", System.getProperty("dataset.check.path"));
        invoke("VALIDATE");
        assertEquals(0, number("SELECT count(*) FROM jobs_v1.plan"));
        invoke("REGISTER");
        invoke("RUN");
        var result = ledger.queryForMap("SELECT * FROM jobs_v1.build_output");
        assertEquals(result.get("manifest_sha"), ledger.queryForObject(
                "SELECT manifest_sha FROM jobs_api_v1.build_outputs WHERE scope='local' AND plan_id=?", String.class, plan));
        assertEquals(data.movies() + data.ratings(), number("SELECT rows_count FROM jobs_v1.build_output"));
        assertEquals(number("SELECT count(*) FROM jobs_v1.job_checkpoint"),
                number("SELECT part_count FROM jobs_v1.build_output"));
        assertTrue(result.get("manifest_sha").toString().matches("[0-9a-f]{64}"));
        assertEquals(List.of("CATALOG_CHECK", "BEHAVIOR_CHECK"), ledger.queryForList(
                "SELECT step FROM jobs_v1.job_step WHERE state='SUCCEEDED' ORDER BY ordinal", String.class));
        assertEquals(0, number("SELECT count(*) FROM jobs_v1.job_checkpoint WHERE payload LIKE '%PrivateTitle%'"));
        invoke("RUN");
        assertEquals(result, ledger.queryForMap("SELECT * FROM jobs_v1.build_output"));
        assertEquals(1, number("SELECT count(*) FROM jobs_v1.job_attempt"));
        assertThrows(PublicErrorException.class, () -> invoke("RESUME",
                "--run-id=" + result.get("run_id"), "--expected-version=2"));
        System.out.printf("DATASET_CHECK movies=%d ratings=%d parts=%s rows=%s%n",
                data.movies(), data.ratings(), result.get("part_count"), result.get("rows_count"));
    }

    /** 用独立 JVM 检查真实非 Web 分支的环境绑定。只传入测试容器连接，禁止继承宿主业务配置。 */
    @Test void standaloneCliRegistersOnlyTheApprovedPlan() throws Exception {
        load("local", null);
        registerCli("local", directory.resolve("input"), false);
    }

    /** 通过真实启动入口验证应用配置、模型指纹和隔离目录的组合。 */
    @Test
    @EnabledIfSystemProperty(named = "dataset.vector.real", matches = "true")
    void standaloneCliRegistersFrozenBge() throws Exception {
        String external = System.getProperty("dataset.check.path");
        assertNotNull(external);
        load("local48", external, "local48");
        var json = ReleaseAuditPlan.JSON.readValue(Files.readAllBytes(directory.resolve(plan + ".json")), ObjectNode.class);
        writeVectorPlan(json, LOCAL_VERSION);
        registerCli("local48", Path.of(external).toRealPath(), true);
    }

    private static final String LOCAL_VERSION = "d85e8601e92e3d6dbe83922b4f79dde1f89f31bad98488d440cec2e6690218ff";

    private void registerCli(String scope, Path input, boolean local) throws Exception {
        standalone(scope, input, local, "REGISTER");
        assertEquals(plan, ledger.queryForObject("SELECT plan_id FROM jobs_v1.plan", String.class));
        assertEquals(0, number("SELECT count(*) FROM jobs_v1.job_run"));
    }

    private void standalone(String scope, Path input, boolean local, String action) throws Exception {
        var cli = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-XX:ActiveProcessorCount=2", "-cp", System.getProperty("surefire.test.class.path",
                System.getProperty("java.class.path")), OfflineApplication.class.getName(),
                "--job=dataset-build", "--action=" + action, "--plan-sha256=" + plan);
        configure(cli, scope, input, local);
        var process = cli.directory(directory.toFile()).redirectErrorStream(true)
                .redirectOutput(directory.resolve("cli.log").toFile()).start();
        try {
            assertTrue(process.waitFor(180, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(0, process.exitValue());
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    private void configure(ProcessBuilder cli, String scope, Path input, boolean local) {
        var env = cli.environment();
        env.clear();
        env.put("JOBS_SCOPE", scope);
        env.put("JOBS_CF_DIR", cf.toString());
        env.put("JOBS_INDEX_DIR", indexes.toString());
        env.put("JOBS_SAMPLE_DIR", samples.toString());
        if (local) {
            env.put("EMBEDDING_PROVIDER", "local");
            env.put("JOBS_VECTOR_DIR", vectors.toString());
        }
        env.put("JOBS_PLAN_DIR", directory.toString());
        env.put("JOBS_JDBC_URL", PG.getJdbcUrl().replace("/dataset_source", "/build_ledger"));
        env.put("DATASET_JDBC_URL", PG.getJdbcUrl());
        for (String name : List.of("JOBS", "DATASET")) {
            env.put(name + "_DB_USER", PG.getUsername());
            env.put(name + "_DB_PASSWORD", PG.getPassword());
        }
        env.put("MOVIELENS_PATH", input.toString());
    }

    /** 使用真实调度、两台独立 JVM 与同一份计划。暂缓首个检查点提交，确保两个请求确实相遇。 */
    @Test
    @EnabledIfSystemProperty(named = "dataset.pipeline.admin", matches = ".+")
    void pipelineCallbacksAcrossTwoWorkers() throws Exception {
        var input = Path.of(System.getProperty("dataset.pipeline.path")).toRealPath();
        projectionPlan(input.toString());
        authorizeProjection();
        try (var redis = projectionRedis(); var admin = new PipelineAdminFixture(directory)) {
            admin.start(Path.of(System.getProperty("dataset.pipeline.admin")).toRealPath());
            for (int id : List.of(81, 82)) {
                var worker = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        "-XX:ActiveProcessorCount=2", "-Xmx768m", "-cp", System.getProperty("surefire.test.class.path",
                        System.getProperty("java.class.path")), OfflineApplication.class.getName(), "--job=release-worker");
                configure(worker, "local", input, false);
                for (String key : List.of("DATASET_REDIS_HOST", "DATASET_REDIS_PORT", "JOBS_FEATURE_PLAN_SHA256")) {
                    worker.environment().put(key, environment.getRequiredProperty(key));
                }
                admin.worker(worker, plan, id);
            }
            try (var gate = ledger.getDataSource().getConnection(); var statement = gate.createStatement()) {
                gate.setAutoCommit(false);
                statement.execute("LOCK TABLE jobs_v1.job_checkpoint IN SHARE MODE");
                admin.schedule(plan);
                // 不持锁等待失败回调。先提交的一方可能已在保存分片时锁住运行行。
                admin.await("SELECT COUNT(*) FROM xxl_job_log WHERE trigger_code=200", "2", 40);
                long end = System.nanoTime() + java.time.Duration.ofSeconds(15).toNanos();
                while (number("SELECT count(*) FROM jobs_v1.job_attempt") == 0 && System.nanoTime() < end) {
                    Thread.sleep(100);
                }
                assertEquals(1, number("SELECT count(*) FROM jobs_v1.job_attempt"));
                assertEquals(0, number("SELECT count(*) FROM jobs_v1.build_output"));
                gate.rollback();
            }
            admin.await("SELECT COUNT(*) FROM xxl_job_log WHERE trigger_code=200 AND handle_code=500 "
                    + "AND handle_msg LIKE '%JOB_ALREADY_RUNNING%'", "1", 60);
            admin.await("SELECT COUNT(*) FROM xxl_job_log WHERE trigger_code=200 AND handle_code=200 "
                    + "AND handle_msg LIKE '%" + plan + "%'", "1", 180);
            String trigger = admin.sql("SELECT CONCAT('xxl/',job_id,'/',id) FROM xxl_job_log WHERE handle_code=200");
            assertEquals(List.of(trigger, trigger), ledger.queryForList(
                    "SELECT trigger_ref FROM jobs_v1.job_attempt WHERE state='SUCCEEDED'", String.class));
            assertEquals(2, number("SELECT count(*) FROM jobs_v1.build_output"));
            assertEquals(176, number("SELECT part_count FROM jobs_v1.build_output WHERE target='SAMPLE_BUILD'"));
            assertEquals("2", admin.sql("SELECT COUNT(DISTINCT executor_address) FROM xxl_job_log"));
            // 由竞争失败的一方重放，必须复核共享文件且不能产生新尝试。
            String retry = admin.sql("SELECT job_id FROM xxl_job_log WHERE handle_code=500");
            assertTrue(retry.matches("[0-9]+"));
            String again = "UPDATE xxl_job_info SET trigger_next_time=UNIX_TIMESTAMP()*1000+7000 WHERE id=" + retry;
            admin.sql(again);
            admin.await("SELECT COUNT(*) FROM xxl_job_log WHERE job_id=" + retry
                    + " AND trigger_code=200 AND handle_code=200 AND handle_msg LIKE '%" + plan + "%'", "1", 90);
            assertEquals(1, number("SELECT count(*) FROM jobs_v1.feature_generation WHERE state='BACKFILLED'"));
            assertEquals("0", redis.execInContainer("redis-cli", "exists", "rec:local:active").getStdout().trim());
            // 仅移除临时目录中的首片，验证历史成功不会掩盖文件丢失。
            Files.delete(upstreamFile("FEATURES", samples, ".features"));
            admin.sql(again);
            admin.await("SELECT COUNT(*) FROM xxl_job_log WHERE job_id=" + retry
                    + " AND trigger_code=200 AND handle_code=500 AND handle_msg LIKE '%JOB_INPUT_INVALID%'", "1", 90);
            assertEquals(2, number("SELECT count(*) FROM jobs_v1.job_attempt"));
            assertEquals(2, number("SELECT count(*) FROM jobs_v1.build_output"));
        }
    }

    @Test void legacyWorkerCannotAcceptBuildCommandsEvenWithTheRightPlanId() throws Exception {
        load("local", null);
        invoke("REGISTER");
        invoke("RUN");
        for (String view : List.of("plans", "runs", "steps", "attempts")) {
            assertEquals(0, number("SELECT count(*) FROM jobs_api_v1." + view));
        }
        // 旧版投递列不包含 pipeline。即使知道新计划的摘要，旧执行器也不得接管。
        String insert = """
                INSERT INTO jobs_api_v1.job_command(scope,command_id,actor,action,plan_id,expected_version,fingerprint)
                VALUES ('local',?,'operator','VALIDATE',?,0,?)
                """;
        assertThrows(DataIntegrityViolationException.class, () -> ledger.update(insert, UUID.randomUUID(), plan, plan));
        String audit = "a".repeat(64);
        ledger.update("""
                INSERT INTO jobs_v1.plan(plan_id,scope,pipeline,business_window,dataset_id,input_digest,revision)
                SELECT ?,scope,'RELEASE_AUDIT',business_window,dataset_id,input_digest,revision FROM jobs_v1.plan
                """, audit);
        assertEquals(1, ledger.update(insert, UUID.randomUUID(), audit, audit));
        assertEquals(audit, ledger.queryForObject("SELECT plan_id FROM jobs_api_v1.plans", String.class));
    }

    @Test void foreignScopeAndMixedJobsAreRejectedBeforeRegistration() throws Exception {
        load("other", null);
        assertThrows(PublicErrorException.class, () -> invoke("REGISTER"));
        assertThrows(PublicErrorException.class, () -> OfflineApplication.main(
                new String[]{"--job=dataset-build", "--job=import-items"}));
        assertEquals(0, number("SELECT count(*) FROM jobs_v1.plan"));
    }

    /** 在所有片已提交后让运行终态写入失败，输出和尝试成功标记都须回滚。 */
    private String failAtCommit() throws Exception {
        load("local", null);
        return failAtCommit(2);
    }

    private String failAtCommit(int parts) throws Exception {
        invoke("REGISTER");
        ledger.execute("ALTER TABLE jobs_v1.job_run ADD CONSTRAINT fail_finish CHECK (state <> 'SUCCEEDED')");
        assertThrows(PublicErrorException.class, () -> invoke("RUN"));
        assertEquals(0, number("SELECT count(*) FROM jobs_v1.build_output"));
        assertEquals(0, number("SELECT count(*) FROM jobs_api_v1.build_outputs"));
        assertEquals(parts, number("SELECT count(*) FROM jobs_v1.job_checkpoint WHERE fence=1"));
        assertEquals(1, number("SELECT count(*) FROM jobs_v1.job_attempt WHERE state='FAILED'"));
        ledger.execute("ALTER TABLE jobs_v1.job_run DROP CONSTRAINT fail_finish");
        return "--run-id=" + ledger.queryForObject("SELECT run_id FROM jobs_v1.job_run WHERE state='FAILED'", UUID.class);
    }

    @Test void resumeRequiresTheOriginalRunAndVersion() throws Exception {
        String run = failAtCommit();
        assertThrows(PublicErrorException.class, () -> invoke("RESUME", "--expected-version=2"));
        assertThrows(PublicErrorException.class, () -> invoke("RESUME", "--run-id=" + UUID.randomUUID(), "--expected-version=2"));
        assertThrows(PublicErrorException.class, () -> invoke("RESUME", run, "--expected-version=1"));
        invoke("RESUME", run, "--expected-version=2");
        assertEquals(1, number("SELECT count(*) FROM jobs_v1.build_output"));
        assertEquals(2, number("SELECT count(*) FROM jobs_v1.job_checkpoint WHERE fence=1"));
        assertEquals(1, number("SELECT count(*) FROM jobs_v1.job_run WHERE state='SUCCEEDED' AND fence=2"));
    }

    @Test void changedCommittedInputCannotBePublishedByResume() throws Exception {
        String run = failAtCommit();
        assertEquals(1, source.update("UPDATE training_v1.rating SET half_stars=1 WHERE row_no=1"));
        assertThrows(PublicErrorException.class, () -> invoke("RESUME", run, "--expected-version=2"));
        assertEquals(0, number("SELECT count(*) FROM jobs_v1.build_output"));
        assertEquals(0, number("SELECT count(*) FROM jobs_api_v1.build_outputs"));
        assertEquals(2, number("SELECT count(*) FROM jobs_v1.job_checkpoint WHERE fence=1"));
    }

    /** 先按现有流程冻结训练集，再把同一快照绑定到本地模型版本。 */
    private String vectorPlan(LocalBgeEmbeddingClient client, EmbeddingProperties props) throws Exception {
        job.bindLocal(client, props);
        var json = ReleaseAuditPlan.JSON.readValue(Files.readAllBytes(directory.resolve(plan + ".json")), ObjectNode.class);
        String version = VectorRevision.of(json.get("scope").asText(), json.get("datasetId").asText(),
                json.get("cutoff").asLong(), client).version();
        writeVectorPlan(json, version);
        return version;
    }

    private void writeVectorPlan(ObjectNode json, String version) throws Exception {
        writePlan(json.put("schemaVersion", 2).put("pipeline", "VECTOR_BUILD").put("vectorVersion", version));
    }

    private void writePlan(ObjectNode json) throws Exception {
        byte[] bytes = ReleaseAuditPlan.JSON.writeValueAsBytes(json);
        plan = JobRunService.hash(bytes);
        Files.write(directory.resolve(plan + ".json"), bytes);
    }

    private LocalBgeEmbeddingClient smallVectorPlan() throws Exception {
        load("local", null);
        var client = mock(LocalBgeEmbeddingClient.class);
        when(client.localOnly()).thenReturn(true);
        when(client.isReady()).thenReturn(true);
        when(client.dimension()).thenReturn(768);
        when(client.indexSpace()).thenReturn("test-bge/cls/true/256");
        var unit = new float[768];
        unit[0] = 1;
        when(client.embedText(anyString())).thenReturn(unit);
        vectorPlan(client, new EmbeddingProperties());
        return client;
    }

    @Test void resumeReusesAllCommittedVectorsWithoutInference() throws Exception {
        var client = smallVectorPlan();
        String run = failAtCommit(4);
        verify(client, times(2)).embedText(anyString());
        invoke("RESUME", run, "--expected-version=2");
        invoke("RUN");
        verify(client, times(2)).embedText(anyString());
        assertEquals(4, number("SELECT count(*) FROM jobs_v1.job_checkpoint WHERE fence=1"));
        assertEquals(List.of("CATALOG_CHECK", "BEHAVIOR_CHECK", "ITEM_VECTOR", "USER_VECTOR"), ledger.queryForList(
                "SELECT step FROM jobs_v1.job_step WHERE state='SUCCEEDED' ORDER BY ordinal", String.class));
        assertEquals(8, number("SELECT rows_count FROM jobs_v1.build_output WHERE part_count=4"));
    }

    /** 模拟文件已落盘但用户检查点未提交，接管者必须用原物品片重建画像。 */
    @Test void resumeAfterItemsRebuildsOnlyMissingUserCheckpoint() throws Exception {
        var client = smallVectorPlan();
        invoke("REGISTER");
        ledger.execute("ALTER TABLE jobs_v1.job_checkpoint ADD CONSTRAINT stop_users CHECK (step <> 'USER_VECTOR')");
        assertThrows(PublicErrorException.class, () -> invoke("RUN"));
        assertEquals(3, number("SELECT count(*) FROM jobs_v1.job_checkpoint WHERE fence=1"));
        assertEquals(0, number("SELECT count(*) FROM jobs_api_v1.build_outputs"));
        ledger.execute("ALTER TABLE jobs_v1.job_checkpoint DROP CONSTRAINT stop_users");
        var run = ledger.queryForObject("SELECT run_id FROM jobs_v1.job_run WHERE state='FAILED'", UUID.class);
        invoke("RESUME", "--run-id=" + run, "--expected-version=2");
        verify(client, times(2)).embedText(anyString());
        assertEquals(1, number("SELECT count(*) FROM jobs_v1.job_checkpoint WHERE step='USER_VECTOR' AND fence=2"));
        assertEquals(1, number("SELECT count(*) FROM jobs_api_v1.build_outputs WHERE target='VECTOR_BUILD'"));
    }

    @Test void changedModelCannotRegisterFrozenVectorPlan() throws Exception {
        var client = smallVectorPlan();
        when(client.indexSpace()).thenReturn("changed-bge/cls/true/256");
        assertThrows(PublicErrorException.class, () -> invoke("REGISTER"));
        assertEquals(0, number("SELECT count(*) FROM jobs_v1.plan"));
        verify(client, never()).embedText(anyString());
    }

    @Test void missingItemPartBlocksResume() throws Exception {
        rejectDamagedPart("ITEM_VECTOR", true);
    }

    @Test void alteredUserPartBlocksResume() throws Exception {
        rejectDamagedPart("USER_VECTOR", false);
    }

    private void rejectDamagedPart(String step, boolean delete) throws Exception {
        var client = smallVectorPlan();
        rejectDamagedPart(step, delete, vectors, ".vec");
        verify(client, times(2)).embedText(anyString());
    }

    private void rejectDamagedPart(String step, boolean delete, Path root, String suffix) throws Exception {
        rejectDamagedPart(step, delete, root, suffix, 4);
    }

    private void rejectDamagedPart(String step, boolean delete, Path root, String suffix, int parts) throws Exception {
        String run = failAtCommit(parts);
        String sha = ledger.queryForObject(
                "SELECT payload::jsonb->>'partSha' FROM jobs_v1.job_checkpoint WHERE step=? AND part=0", String.class, step);
        Path file = root.resolve(plan + "-" + step + "-0-" + sha + suffix);
        if (delete) {
            Files.delete(file);
        } else {
            var bytes = Files.readAllBytes(file);
            bytes[bytes.length - 1] ^= 1;
            Files.write(file, bytes);
        }
        assertThrows(PublicErrorException.class, () -> invoke("RESUME", run, "--expected-version=2"));
        assertEquals(0, number("SELECT count(*) FROM jobs_v1.build_output"));
        assertEquals(parts, number("SELECT count(*) FROM jobs_v1.job_checkpoint WHERE fence=1"));
    }

    /** 仅显式开启时加载宿主 BGE。训练源、运行账、分片目录均为测试独占。 */
    @Test
    @EnabledIfSystemProperty(named = "dataset.vector.real", matches = "true")
    void realLocalBgeBuildsFrozenMovieLens() throws Exception {
        buildFrozenBge();
    }

    private void buildFrozenBge() throws Exception {
        String external = System.getProperty("dataset.check.path");
        assertNotNull(external, "请指定完整 MovieLens 目录");
        var data = load("local48", external, "local48");
        assertEquals(9742, data.movies());
        assertEquals(100836, data.ratings());
        try (var context = new AnnotationConfigApplicationContext()) {
            var props = new EmbeddingProperties();
            props.setProvider("local");
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource(
                    "test", Map.of("recsys.embedding.provider", "local")));
            context.registerBean(EmbeddingProperties.class, () -> props);
            context.register(LocalBgeEmbeddingClient.class);
            context.refresh();
            var client = context.getBean(LocalBgeEmbeddingClient.class);
            assertTrue(client.isReady());
            String version = vectorPlan(client, props);
            assertEquals(LOCAL_VERSION, version);
            invoke("REGISTER");
            invoke("RUN");
            var items = source.queryForList("SELECT item_id FROM training_v1.published_movie ORDER BY item_id", Long.class);
            var users = source.queryForList(
                    "SELECT DISTINCT user_id FROM training_v1.published_rating WHERE rating >= 4 ORDER BY user_id", Long.class);
            assertEquals(609, users.size());
            assertFalse(users.contains(442L));
            verifyParts("ITEM_VECTOR", items, version);
            verifyParts("USER_VECTOR", users, version);
            assertEquals(data.movies() + data.ratings() + 9742 + 609, number("SELECT rows_count FROM jobs_v1.build_output"));
            System.out.printf("VECTOR_BUILD version=%s items=%d users=%d skipped=442 parts=%d rows=%d%n",
                    version, items.size(), users.size(), number("SELECT part_count FROM jobs_v1.build_output"),
                    number("SELECT rows_count FROM jobs_v1.build_output"));
        }
    }

    /** 按源库独立排序的实体集逐片回读，检查实际文件覆盖范围。 */
    private void verifyParts(String step, List<Long> ids, String version) throws Exception {
        var store = new VectorPartStore(vectors, plan);
        var payloads = ledger.queryForList(
                "SELECT payload FROM jobs_v1.job_checkpoint WHERE step=? ORDER BY part", String.class, step);
        assertEquals(Math.ceilDiv(ids.size(), 128), payloads.size());
        for (int part = 0; part < payloads.size(); part++) {
            var payload = ReleaseAuditPlan.JSON.readTree(payloads.get(part));
            var expected = ids.subList(part * 128, Math.min(ids.size(), (part + 1) * 128));
            assertEquals(version, payload.path("vectorVersion").asText());
            assertEquals(expected.size(), payload.path("rows").asInt());
            var actual = store.read(step, part, payload.path("partSha").asText(), expected);
            assertEquals(java.util.Set.copyOf(expected), actual.keySet());
        }
    }

    /** 复用同一冻结训练集，计划只切换协议和目标，不依赖 BGE。 */
    private DatasetPreflightJob.Summary prepareCf(String external) throws Exception {
        var data = load("local", external);
        var json = ReleaseAuditPlan.JSON.readValue(Files.readAllBytes(directory.resolve(plan + ".json")), ObjectNode.class);
        writePlan(json.put("schemaVersion", 3).put("pipeline", "CF_BUILD"));
        return data;
    }

    @Test void resumeCfReusesCommittedPartsAndReplaysOneManifest() throws Exception {
        prepareCf(null);
        invoke("VALIDATE");
        String run = failAtCommit(4);
        invoke("RESUME", run, "--expected-version=2");
        var receipt = ledger.queryForMap("SELECT * FROM jobs_api_v1.build_outputs WHERE target='CF_BUILD'");
        invoke("RUN");
        assertEquals(receipt, ledger.queryForMap("SELECT * FROM jobs_api_v1.build_outputs"));
        assertEquals(2, number("SELECT count(*) FROM jobs_v1.job_attempt"));
        assertEquals(4, number("SELECT count(*) FROM jobs_v1.job_checkpoint WHERE fence=1"));
        assertEquals(List.of("CATALOG_CHECK", "BEHAVIOR_CHECK", "ITEM_CF", "USER_CF"), ledger.queryForList(
                "SELECT step FROM jobs_v1.job_step WHERE state='SUCCEEDED' ORDER BY ordinal", String.class));
        // 样本仅有一条正反馈。没有邻居的两个目标也必须留下空行。
        assertEquals(7, number("SELECT rows_count FROM jobs_v1.build_output WHERE part_count=4"));
        assertEquals(0, verifyRankedParts("ITEM_CF", List.of(7L), Map.of()));
        assertEquals(0, verifyRankedParts("USER_CF", List.of(2L), Map.of()));
    }

    @Test void missingItemCfPartBlocksResume() throws Exception {
        prepareCf(null);
        rejectDamagedPart("ITEM_CF", true, cf, ".cf");
    }

    @Test void changedUserCfPartBlocksResume() throws Exception {
        prepareCf(null);
        rejectDamagedPart("USER_CF", false, cf, ".cf");
    }

    /** 对照既有特征作业全量计算的结果，独立从训练库按事件与原行号确定截断后的目标集合。 */
    @Test
    @EnabledIfSystemProperty(named = "dataset.cf.real", matches = "true")
    void realCfBuildsFrozenMovieLens() throws Exception {
        String external = System.getProperty("dataset.check.path");
        assertNotNull(external, "请指定完整 MovieLens 目录");
        var data = prepareCf(external);
        assertEquals(9742, data.movies());
        assertEquals(100836, data.ratings());
        registerCli("local", Path.of(external).toRealPath(), false);
        invoke("RUN");
        var items = recentPositiveItems();
        var users = source.queryForList(
                "SELECT DISTINCT user_id FROM training_v1.published_rating WHERE rating >= 4 ORDER BY user_id", Long.class);
        assertEquals(6191, items.size());
        assertEquals(609, users.size());
        var mapper = new SqlSessionTemplate(SpringSqlSessions.create(database(PG.getJdbcUrl()),
                "classpath*:mapper/offline/dataset/*.xml")).getMapper(DatasetMapper.class);
        var legacy = DatasetFeaturesJob.aggregate(mapper, data.digest(), data.end(), true, null).indexes();
        int itemEdges = verifyRankedParts("ITEM_CF", items, legacy.itemCf());
        int userEdges = verifyRankedParts("USER_CF", users, legacy.userCf());
        // 两个入口共享邻接表实现。另用独立集合交集公式复算的基准，防止两个入口同时漂移。
        assertEquals(305084, itemEdges);
        assertEquals(30450, userEdges);
        assertEquals(0.10246640146632488, legacy.itemCf().get(1L).get(3114L), 1e-12);
        assertEquals(2.3055495594803577, legacy.userCf().get(1L).get(589L), 1e-12);
        int rows = number("SELECT rows_count FROM jobs_api_v1.build_outputs WHERE target='CF_BUILD'");
        int parts = number("SELECT part_count FROM jobs_v1.build_output");
        assertEquals(data.movies() + data.ratings() + items.size() + users.size(), rows);
        assertEquals(26 + Math.ceilDiv(items.size(), 128) + Math.ceilDiv(users.size(), 128), parts);
        System.out.printf("CF_BUILD items=%d users=%d itemEdges=%d userEdges=%d parts=%d rows=%d%n",
                items.size(), users.size(), itemEdges, userEdges, parts, rows);
    }

    private List<Long> recentPositiveItems() {
        return source.queryForList("""
                SELECT DISTINCT item_id FROM (
                    SELECT item_id, row_number() OVER (
                        PARTITION BY user_id ORDER BY event_seconds DESC, row_no DESC
                    ) AS pos FROM training_v1.published_rating WHERE rating >= 4
                ) ranked WHERE pos <= 500 ORDER BY item_id
                """, Long.class);
    }

    /** 逐片核对所有行和候选分数。原索引省略无邻居目标，新协议要显式保留空行。 */
    private int verifyRankedParts(String step, List<Long> ids, Map<Long, Map<Long, Double>> legacy) throws Exception {
        var indexStore = "SWING".equals(step) ? new IndexPartStore(indexes, plan) : null;
        var cfStore = indexStore == null ? new CfPartStore(cf, plan) : null;
        var payloads = ledger.queryForList(
                "SELECT payload FROM jobs_v1.job_checkpoint WHERE step=? ORDER BY part", String.class, step);
        assertEquals(Math.ceilDiv(ids.size(), 128), payloads.size());
        int edges = 0;
        for (int part = 0; part < payloads.size(); part++) {
            var payload = ReleaseAuditPlan.JSON.readTree(payloads.get(part));
            var expected = ids.subList(part * 128, Math.min(ids.size(), (part + 1) * 128));
            assertEquals(expected.size(), payload.path("rows").asInt());
            var sha = payload.path("partSha").asText();
            var actual = indexStore == null ? cfStore.read(step, part, sha, expected) : indexStore.swing(part, sha);
            assertEquals(java.util.Set.copyOf(expected), actual.keySet());
            for (var row : actual.entrySet()) {
                var scores = new java.util.TreeMap<Long, Double>();
                for (var score : row.getValue()) assertNull(scores.put(score.id(), score.score()));
                assertEquals(legacy.getOrDefault(row.getKey(), Map.of()), scores);
                edges += scores.size();
            }
        }
        assertEquals(legacy.values().stream().mapToInt(Map::size).sum(), edges);
        return edges;
    }

    private DatasetPreflightJob.Summary prepareIndexes(String external) throws Exception {
        var data = load("local", external);
        var json = ReleaseAuditPlan.JSON.readValue(Files.readAllBytes(directory.resolve(plan + ".json")), ObjectNode.class);
        writePlan(json.put("schemaVersion", 4).put("pipeline", "INDEX_BUILD"));
        return data;
    }

    private IdfJob.IdfSnapshot readIdf() throws Exception {
        String sha = ledger.queryForObject(
                "SELECT payload::jsonb->>'partSha' FROM jobs_v1.job_checkpoint WHERE step='IDF' AND part=0", String.class);
        return new IndexPartStore(indexes, plan).idf(sha);
    }

    /** 已持久化各文档片，接管者需要从分片恢复统计量，再生成唯一的一份全局词表。 */
    @Test void resumesIdfFromCommittedDocumentsAndReplaysOneManifest() throws Exception {
        prepareIndexes(null);
        invoke("VALIDATE");
        invoke("REGISTER");
        ledger.execute("ALTER TABLE jobs_v1.job_checkpoint ADD CONSTRAINT stop_idf CHECK (step <> 'IDF')");
        assertThrows(PublicErrorException.class, () -> invoke("RUN"));
        assertEquals(5, number("SELECT count(*) FROM jobs_v1.job_checkpoint WHERE fence=1"));
        assertEquals(1, number("SELECT count(*) FROM jobs_v1.job_checkpoint WHERE step='IDF_DOC'"));
        assertEquals(0, number("SELECT count(*) FROM jobs_api_v1.build_outputs"));
        ledger.execute("ALTER TABLE jobs_v1.job_checkpoint DROP CONSTRAINT stop_idf");
        var run = ledger.queryForObject("SELECT run_id FROM jobs_v1.job_run WHERE state='FAILED'", UUID.class);
        invoke("RESUME", "--run-id=" + run, "--expected-version=2");
        assertEquals(1, number("SELECT count(*) FROM jobs_v1.job_checkpoint WHERE step='IDF' AND fence=2"));
        assertEquals(List.of("CATALOG_CHECK", "BEHAVIOR_CHECK", "SWING", "HOT", "IDF_DOC", "IDF"),
                ledger.queryForList("SELECT step FROM jobs_v1.job_step WHERE state='SUCCEEDED' ORDER BY ordinal", String.class));
        assertEquals(0, verifyRankedParts("SWING", List.of(7L), Map.of()));
        var idf = readIdf();
        assertEquals(2, idf.totalDocuments());
        assertFalse(idf.lexemes().isEmpty());
        assertEquals(0, number("SELECT count(*) FROM jobs_v1.job_checkpoint WHERE payload ILIKE '%privatetitle%'"));
        var receipt = ledger.queryForMap("SELECT * FROM jobs_api_v1.build_outputs WHERE target='INDEX_BUILD'");
        invoke("RUN");
        assertEquals(receipt, ledger.queryForMap("SELECT * FROM jobs_api_v1.build_outputs"));
        assertEquals(2, number("SELECT count(*) FROM jobs_v1.job_attempt"));
        assertEquals(10, number("SELECT rows_count FROM jobs_v1.build_output WHERE part_count=6"));
    }

    /** 模拟登记后词典输入变化，拒绝在原运行身份下重新计算。 */
    @Test void changedDictionaryIdentityCannotClaimRun() throws Exception {
        prepareIndexes(null);
        invoke("REGISTER");
        assertEquals(1, ledger.update("UPDATE jobs_v1.plan SET input_digest=? WHERE plan_id=?", "e".repeat(64), plan));
        assertThrows(PublicErrorException.class, () -> invoke("RUN"));
        assertEquals(0, number("SELECT count(*) FROM jobs_v1.job_run"));
        assertEquals(0, number("SELECT count(*) FROM jobs_v1.job_checkpoint"));
    }

    @Test void missingHotPartBlocksIndexResume() throws Exception {
        prepareIndexes(null);
        rejectDamagedPart("HOT", true, indexes, ".idx", 6);
    }

    @Test void changedIdfDocumentPartBlocksIndexResume() throws Exception {
        prepareIndexes(null);
        rejectDamagedPart("IDF_DOC", false, indexes, ".idx", 6);
    }

    /** 对照旧入口的完整排名、词表和全部得分，另按独立用户交集计算结果核定边数及样本分数。 */
    @Test
    @EnabledIfSystemProperty(named = "dataset.index.real", matches = "true")
    void realIndexesBuildFrozenMovieLens() throws Exception {
        String external = System.getProperty("dataset.check.path");
        assertNotNull(external, "请指定完整 MovieLens 目录");
        var data = prepareIndexes(external);
        assertEquals(9742, data.movies());
        assertEquals(100836, data.ratings());
        registerCli("local", Path.of(external).toRealPath(), false);
        invoke("RUN");
        var mapper = new SqlSessionTemplate(SpringSqlSessions.create(database(PG.getJdbcUrl()),
                "classpath*:mapper/offline/dataset/*.xml")).getMapper(DatasetMapper.class);
        var legacy = DatasetFeaturesJob.aggregate(mapper, data.digest(), data.end(), true, null);
        var items = recentPositiveItems();
        assertEquals(6191, items.size());
        var swing = legacy.indexes().swing();
        int edges = verifyRankedParts("SWING", items, swing);
        assertEquals(3629, swing.size());
        assertEquals(161159, edges);
        assertEquals(301.91542718093484, swing.get(1L).get(318L), 1e-10);
        var hot = legacy.hot().entrySet().stream().sorted(Map.Entry.<Long, Double>comparingByValue().reversed()
                        .thenComparing(Map.Entry.comparingByKey()))
                .map(e -> new DatasetCfParts.Score(e.getKey(), e.getValue())).toList();
        assertEquals(6298, hot.size());
        assertEquals(211806.5, hot.stream().mapToDouble(DatasetCfParts.Score::score).sum());
        var store = new IndexPartStore(indexes, plan);
        var hashes = ledger.queryForList(
                "SELECT payload::jsonb->>'partSha' FROM jobs_v1.job_checkpoint WHERE step='HOT' ORDER BY part", String.class);
        assertEquals(Math.ceilDiv(hot.size(), 128), hashes.size());
        for (int part = 0; part < hashes.size(); part++) {
            assertEquals(hot.subList(part * 128, Math.min(hot.size(), (part + 1) * 128)), store.hot(part, hashes.get(part)));
        }
        var idf = readIdf();
        assertEquals(data.movies(), idf.totalDocuments());
        assertEquals(legacy.indexes().idf(), idf);
        int docs = number("SELECT count(*) FROM jobs_v1.job_checkpoint WHERE step='IDF_DOC'");
        assertEquals(Math.ceilDiv(data.movies(), 512), docs);
        assertEquals(data.movies(), number(
                "SELECT sum((payload::jsonb->>'rows')::int) FROM jobs_v1.job_checkpoint WHERE step='IDF_DOC'"));
        int rows = number("SELECT rows_count FROM jobs_api_v1.build_outputs WHERE target='INDEX_BUILD'");
        int parts = number("SELECT part_count FROM jobs_v1.build_output");
        assertEquals(data.movies() + data.ratings() + items.size() + hot.size() + data.movies() + 1, rows);
        assertEquals(26 + Math.ceilDiv(items.size(), 128) + hashes.size() + docs + 1, parts);
        System.out.printf("INDEX_BUILD items=%d swingEdges=%d hot=%d docs=%d lexemes=%d terms=%d parts=%d rows=%d%n",
                items.size(), edges, hot.size(), idf.totalDocuments(), idf.lexemes().size(), idf.rawTerms().size(), parts, rows);
    }

    private DatasetPreflightJob.Summary prepareSamples(String external, int dimensions) throws Exception {
        var data = load("local", external);
        var json = ReleaseAuditPlan.JSON.readValue(Files.readAllBytes(directory.resolve(plan + ".json")), ObjectNode.class);
        writePlan(json.put("schemaVersion", 5).put("pipeline", "SAMPLE_BUILD").put("dimensions", dimensions));
        return data;
    }

    private Path exportSamples() throws Exception {
        String sha = ledger.queryForObject(
                "SELECT manifest_sha FROM jobs_api_v1.build_outputs WHERE target='SAMPLE_BUILD'", String.class);
        invoke("EXPORT");
        return samples.resolve(plan + "-" + sha);
    }

    /** 让第二种样本的检查点提交失败，已完成的特征片与单目标片必须可接管。 */
    @Test void resumeSamplesAndExportOneImmutableManifest() throws Exception {
        prepareSamples(null, 5);
        invoke("REGISTER");
        ledger.execute("ALTER TABLE jobs_v1.job_checkpoint ADD CONSTRAINT stop_mt CHECK (step <> 'SAMPLES_MT')");
        assertThrows(PublicErrorException.class, () -> invoke("RUN"));
        assertThrows(PublicErrorException.class, () -> invoke("EXPORT"));
        assertEquals(4, number("SELECT count(*) FROM jobs_v1.job_checkpoint WHERE fence=1"));
        ledger.execute("ALTER TABLE jobs_v1.job_checkpoint DROP CONSTRAINT stop_mt");
        var id = ledger.queryForObject("SELECT run_id FROM jobs_v1.job_run WHERE state='FAILED'", UUID.class);
        invoke("RESUME", "--run-id=" + id, "--expected-version=2");
        invoke("RUN");
        assertEquals(2, number("SELECT count(*) FROM jobs_v1.job_attempt"));
        assertEquals(4, number("SELECT count(*) FROM jobs_v1.job_checkpoint WHERE fence=1"));
        assertEquals(1, number("SELECT count(*) FROM jobs_v1.job_checkpoint WHERE step='SAMPLES_MT' AND fence=2"));
        assertEquals(List.of("CATALOG_CHECK", "BEHAVIOR_CHECK", "FEATURES", "SAMPLES", "SAMPLES_MT"),
                ledger.queryForList("SELECT step FROM jobs_v1.job_step WHERE state='SUCCEEDED' ORDER BY ordinal", String.class));
        // 两个物品、三次评分。用户 2 已看过另一个物品，最后一次高分无法配对负例。
        assertEquals(14, number("SELECT rows_count FROM jobs_v1.build_output WHERE part_count=5"));
        var root = exportSamples();
        var single = root.resolve("single/samples.csv");
        var multi = root.resolve("multi/samples_mt.csv");
        assertEquals(2, Files.readAllLines(single).size());
        assertEquals(6, Files.readAllLines(multi).size());
        var manifest = ReleaseAuditPlan.JSON.readTree(Files.readAllBytes(root.resolve("single/samples.manifest.json")));
        assertEquals("training_v1.published_rating", manifest.path("source").asText());
        assertEquals(5, manifest.path("denseOrder").size());
        assertEquals(2, manifest.at("/counts/valid/shortfall").asInt());
        assertEquals(2, manifest.at("/counts/train/excluded").asInt());
        var bytes = Files.readAllBytes(single);
        assertEquals(root, exportSamples());
        assertArrayEquals(bytes, Files.readAllBytes(single));
        Files.writeString(single, "damaged");
        assertThrows(PublicErrorException.class, () -> invoke("EXPORT"));
        assertEquals("damaged", Files.readString(single));
    }

    @Test void missingFeaturesBlockResume() throws Exception {
        prepareSamples(null, 8);
        rejectDamagedPart("FEATURES", true, samples, ".features", 5);
    }

    @Test void alteredSampleCsvBlocksResume() throws Exception {
        prepareSamples(null, 5);
        rejectDamagedPart("SAMPLES_MT", false, samples, ".csv", 5);
    }

    @Test void rejectsUnknownSampleWidthBeforeRegistration() throws Exception {
        prepareSamples(null, 6);
        assertThrows(PublicErrorException.class, () -> invoke("REGISTER"));
        assertEquals(0, number("SELECT count(*) FROM jobs_v1.plan"));
    }

    private record SampleEvent(long user, long item, boolean liked, long seconds) {}

    /** 由训练库独立重建时间线，按每个事件核对分片、合并文件、标签和历史。 */
    @Test
    @EnabledIfSystemProperty(named = "dataset.sample.real", matches = "true")
    void realSamplesBuildFrozenMovieLens() throws Exception {
        String external = System.getProperty("dataset.check.path");
        assertNotNull(external, "请指定完整 MovieLens 目录");
        var data = prepareSamples(external, 8);
        registerCli("local", Path.of(external).toRealPath(), false);
        invoke("RUN");
        var root = exportSamples();
        var events = source.query("""
                SELECT user_id,item_id,rating>=4 AS liked,event_seconds
                FROM training_v1.published_rating ORDER BY event_seconds,row_no
                """, (rs, n) -> new SampleEvent(rs.getLong(1), rs.getLong(2), rs.getBoolean(3), rs.getLong(4)));
        assertEquals(100836, events.size());
        long split = events.get(events.size() * 4 / 5).seconds();
        assertEquals(1458635171L, split);
        assertEquals(80668, events.stream().filter(e -> e.seconds() < split).count());
        var categories = new java.util.HashMap<Long, String>();
        source.query("SELECT item_id,genres FROM training_v1.published_movie", rs -> {
            String value = rs.getString(2).split("\\|", 2)[0].strip();
            categories.put(rs.getLong(1), value.equals("(no genres listed)") ? "Unknown" : value);
        });
        int single = verifySampleCsv(root.resolve("single/samples.csv"), events, categories, false, split);
        int multi = verifySampleCsv(root.resolve("multi/samples_mt.csv"), events, categories, true, split);
        assertEquals(48580 * 3, single);
        assertEquals(100836 * 3, multi);
        int parts = number("SELECT part_count FROM jobs_v1.build_output");
        int rows = number("SELECT rows_count FROM jobs_v1.build_output");
        assertEquals(26 + 3 * Math.ceilDiv(events.size(), 2048), parts);
        assertEquals(data.movies() + 2 * data.ratings() + single + multi, rows);
        String contract = System.getProperty("dataset.sample.contract");
        if (contract != null) checkTrainingReader(Path.of(contract), root);
        System.out.printf("SAMPLE_BUILD features=%d split=%d single=%d multi=%d parts=%d rows=%d python=%b%n",
                events.size(), split, single, multi, parts, rows, contract != null);
    }

    /** 两路全量数据均有足够未看物品，每个有效事件恰有两条不同的负例。 */
    private int verifySampleCsv(Path merged, List<SampleEvent> events, Map<Long, String> categories,
                                boolean multi, long split) throws Exception {
        String step = multi ? "SAMPLES_MT" : "SAMPLES";
        var payloads = ledger.queryForList(
                "SELECT payload FROM jobs_v1.job_checkpoint WHERE step=? ORDER BY part", String.class, step);
        assertEquals(Math.ceilDiv(events.size(), 2048), payloads.size());
        var seen = new java.util.HashMap<Long, java.util.Set<Long>>();
        var history = new java.util.HashMap<Long, java.util.Deque<Long>>();
        int through = 0, total = 0;
        try (var exported = Files.newBufferedReader(merged)) {
            String header = exported.readLine();
            assertEquals(multi ? 18 : 13, header.split(",").length);
            for (int part = 0; part < payloads.size(); part++) {
                var proof = ReleaseAuditPlan.JSON.readTree(payloads.get(part));
                assertEquals(split, proof.path("split").asLong());
                String sha = proof.path("partSha").asText();
                var file = samples.resolve(plan + "-" + step + "-" + part + "-" + sha + ".csv");
                assertEquals(sha, JobRunService.hash(Files.readAllBytes(file)));
                int train = 0, positives = 0, excluded = 0;
                try (var csv = Files.newBufferedReader(file)) {
                    assertEquals(header, csv.readLine());
                    for (int i = part * 2048; i < Math.min((part + 1) * 2048, events.size()); i++) {
                        var event = events.get(i);
                        if (i == through) {
                            // 进入下一秒才写入上一秒的全部兴趣，同秒候选均从负例集合中排除。
                            int prior = i - 1;
                            while (prior >= 0 && events.get(prior).seconds() == events.get(i - 1).seconds()) prior--;
                            for (int j = prior + 1; j < i; j++) {
                                var e = events.get(j);
                                if (!e.liked()) continue;
                                var queue = history.computeIfAbsent(e.user(), k -> new java.util.ArrayDeque<>());
                                queue.addLast(e.item());
                                if (queue.size() > 20) queue.removeFirst();
                            }
                            while (through < events.size() && events.get(through).seconds() == event.seconds()) {
                                var e = events.get(through++);
                                seen.computeIfAbsent(e.user(), k -> new java.util.HashSet<>()).add(e.item());
                            }
                        }
                        if (!multi && !event.liked()) { excluded++; continue; }
                        positives++;
                        boolean training = event.seconds() < split;
                        if (training) train += 3;
                        var queue = history.get(event.user());
                        List<Long> ids = multi && queue != null ? List.copyOf(queue) : List.of();
                        String seq = ids.stream().map(String::valueOf).collect(java.util.stream.Collectors.joining("|"));
                        String cats = ids.stream().map(categories::get).collect(java.util.stream.Collectors.joining("|"));
                        long firstNegative = 0;
                        for (int k = 0; k < 3; k++) {
                            var row = csv.readLine();
                            assertNotNull(row);
                            assertEquals(row, exported.readLine());
                            var fields = row.split(",", -1);
                            assertEquals(multi ? 18 : 13, fields.length);
                            assertEquals(k == 0 ? "1" : "0", fields[0]);
                            int user = multi ? 2 : 1;
                            assertEquals(event.user(), Long.parseLong(fields[user]));
                            long item = Long.parseLong(fields[user + 1]);
                            if (k == 0) assertEquals(event.item(), item);
                            else {
                                assertFalse(seen.get(event.user()).contains(item));
                                assertNotEquals(firstNegative, item);
                                firstNegative = item;
                            }
                            assertEquals(categories.get(item), fields[user + 2]);
                            assertEquals(training ? "train" : "valid", fields[fields.length - 1]);
                            if (multi) {
                                assertEquals(k == 0 && event.liked() ? "1" : "0", fields[1]);
                                assertEquals(seq, fields[13]);
                                assertEquals(cats, fields[14]);
                                assertEquals(Integer.toString(ids.size()), fields[15]);
                                assertEquals("0", fields[16]);
                            }
                        }
                    }
                    assertNull(csv.readLine());
                }
                assertEquals(positives * 3, proof.path("rows").asInt());
                assertEquals(train, proof.path("train").asInt());
                assertEquals(positives, proof.path("positive").asInt());
                assertEquals(excluded, proof.path("excluded").asInt());
                assertEquals(0, proof.path("shortfall").asInt(-1));
                total += positives * 3;
            }
            assertNull(exported.readLine());
        }
        return total;
    }

    /** 使用项目训练入口对两路 CSV 及各自清单做跨语言验收，不安装依赖或写入字节码。 */
    private void checkTrainingReader(Path contract, Path root) throws Exception {
        assertTrue(contract.isAbsolute());
        // 子进程不能直接写入 Surefire 的协议流，输出只保存在测试临时目录。
        var report = directory.resolve("training-reader.log");
        var proc = new ProcessBuilder("python3", "-B", "-c", """
                from pathlib import Path
                import sys
                import feedback_contract as c
                for folder, kind in [('single', c.RATING), ('multi', c.INTERACTION)]:
                    path = Path(sys.argv[1]) / folder / c.FILES[kind]
                    pin = c.sha(path.with_name(c.MANIFEST).read_bytes())
                    m, _ = c.load_samples(path, pin, {kind}, c.columns(kind, c.EXTENDED))
                    c.require(m['source'] == 'training_v1.published_rating' and m['seed'] == 42)
                    c.require(m['splitAtMs'] == 1458635171000)
                    if sys.argv[2] == 'true':
                        import os
                        os.environ.update(RECSYS_SAMPLE_DIR=str(path.parent), RECSYS_SAMPLE_MANIFEST_SHA256=pin)
                        frame = c.read_frame(path, kind, extended=True)
                        c.require(len(frame) == (145740 if kind == c.RATING else 302508))
                        c.require(len(c.training_rows(frame)) == (117762 if kind == c.RATING else 242004))
                        print('SAMPLE_FRAME', kind, len(frame), len(c.training_rows(frame)), flush=True)
                        del frame
                """, root.toString(), System.getProperty("dataset.sample.pandas", "false")).directory(contract.toFile())
                .redirectErrorStream(true).redirectOutput(report.toFile()).start();
        try {
            assertTrue(proc.waitFor(240, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(0, proc.exitValue(), () -> "训练入口校验失败，见测试输出 " + report.getFileName());
            if (Boolean.getBoolean("dataset.sample.pandas")) {
                var output = Files.readAllLines(report);
                assertTrue(output.contains("SAMPLE_FRAME RATING_PROXY 145740 117762"));
                assertTrue(output.contains("SAMPLE_FRAME INTERACTION_PROXY 302508 242004"));
            }
        } finally {
            if (proc.isAlive()) proc.destroyForcibly();
        }
    }

    /** 沿用已成功的向量计划及同一训练库快照，不再次导入或清空数据。 */
    private void prepareQuality(boolean finishIndex) throws Exception {
        String vector = plan;
        var json = ReleaseAuditPlan.JSON.readValue(Files.readAllBytes(directory.resolve(vector + ".json")), ObjectNode.class);
        json.remove("vectorVersion");
        writePlan(json.put("schemaVersion", 4).put("pipeline", "INDEX_BUILD"));
        invoke("REGISTER");
        if (finishIndex) invoke("RUN");
        String index = plan;
        writePlan(json.put("schemaVersion", 6).put("pipeline", "QUALITY_CHECK")
                .put("vectorPlan", vector).put("indexPlan", index));
    }

    private LocalBgeEmbeddingClient smallQuality(boolean finishIndex) throws Exception {
        var client = smallVectorPlan();
        invoke("REGISTER");
        invoke("RUN");
        prepareQuality(finishIndex);
        return client;
    }

    /** 质量片只能回指上游的成功清单，不能携带原始样本或本地路径。 */
    private void verifyMetrics(int movies, int profiles, int users, int hot, int parts, int rows) throws Exception {
        var receipt = ledger.queryForMap("SELECT * FROM jobs_api_v1.build_outputs WHERE target='QUALITY_CHECK'");
        assertEquals(plan, receipt.get("plan_id"));
        assertEquals(parts, receipt.get("part_count"));
        assertEquals(rows, ((Number) receipt.get("rows_count")).intValue());
        assertEquals(List.of("CATALOG_CHECK", "BEHAVIOR_CHECK", "QUALITY"), ledger.queryForList(
                "SELECT step FROM jobs_v1.job_step WHERE run_id=? AND state='SUCCEEDED' ORDER BY ordinal",
                String.class, receipt.get("run_id")));
        var metrics = ledger.queryForList(
                "SELECT payload FROM jobs_v1.job_checkpoint WHERE run_id=? AND step='QUALITY' ORDER BY part",
                String.class, receipt.get("run_id"));
        assertEquals(3, metrics.size());
        var names = List.of("ITEM_VECTOR", "USER_VECTOR", "HOT");
        var numerators = List.of(movies, profiles, hot);
        var denominators = List.of(movies, users, hot);
        for (int i = 0; i < metrics.size(); i++) {
            var metric = ReleaseAuditPlan.JSON.readTree(metrics.get(i));
            String sourceSha = ledger.queryForObject(
                    "SELECT manifest_sha FROM jobs_api_v1.build_outputs WHERE target=?", String.class,
                    i == 2 ? "INDEX_BUILD" : "VECTOR_BUILD");
            assertEquals(names.get(i), metric.path("metric").asText());
            assertEquals(numerators.get(i).intValue(), metric.path("numerator").asInt());
            assertEquals(denominators.get(i).intValue(), metric.path("denominator").asInt());
            assertEquals(sourceSha, metric.path("sourceSha").asText());
            assertEquals(1, metric.path("rows").asInt());
            assertFalse(metrics.get(i).contains("PrivateTitle") || metrics.get(i).contains(directory.toString()));
        }
    }

    @Test void qualityReplaysReadOnlyMetrics() throws Exception {
        var client = smallQuality(true);
        var upstream = ledger.queryForList("SELECT * FROM jobs_api_v1.build_outputs ORDER BY target");
        invoke("REGISTER");
        invoke("RUN");
        invoke("RUN");
        verifyMetrics(2, 1, 2, 1, 5, 8);
        assertEquals(3, number("SELECT count(*) FROM jobs_v1.job_attempt"));
        assertEquals(upstream, ledger.queryForList(
                "SELECT * FROM jobs_api_v1.build_outputs WHERE target <> 'QUALITY_CHECK' ORDER BY target"));
        verify(client, times(2)).embedText(anyString());
    }

    @Test void unfinishedIndexCannotRegisterQuality() throws Exception {
        smallQuality(false);
        assertThrows(PublicErrorException.class, () -> invoke("REGISTER"));
        assertEquals(0, number("SELECT count(*) FROM jobs_v1.plan WHERE pipeline='QUALITY_CHECK'"));
    }

    private Path upstreamFile(String step, Path root, String suffix) {
        var row = ledger.queryForMap("""
                SELECT r.plan_id,c.payload::jsonb->>'partSha' AS sha FROM jobs_v1.job_checkpoint c
                JOIN jobs_v1.job_run r USING(run_id) WHERE c.step=? AND c.part=0
                """, step);
        return root.resolve(row.get("plan_id") + "-" + step + "-0-" + row.get("sha") + suffix);
    }

    @Test void swappedSuccessfulPlansCannotRegisterQuality() throws Exception {
        smallQuality(true);
        var json = ReleaseAuditPlan.JSON.readValue(Files.readAllBytes(directory.resolve(plan + ".json")), ObjectNode.class);
        String vector = json.get("vectorPlan").asText();
        String index = json.get("indexPlan").asText();
        writePlan(json.put("vectorPlan", index).put("indexPlan", vector));
        assertThrows(PublicErrorException.class, () -> invoke("REGISTER"));
        assertEquals(0, number("SELECT count(*) FROM jobs_v1.plan WHERE pipeline='QUALITY_CHECK'"));
    }

    @Test void changedInputScopeCannotSupplyCoverageEvidence() throws Exception {
        smallQuality(true);
        assertEquals(1, ledger.update("UPDATE jobs_v1.plan SET scope='other' WHERE pipeline='INDEX_BUILD'"));
        assertThrows(PublicErrorException.class, () -> invoke("REGISTER"));
        assertEquals(0, number("SELECT count(*) FROM jobs_v1.plan WHERE pipeline='QUALITY_CHECK'"));
    }

    @Test void missingVectorBlocksQuality() throws Exception {
        smallQuality(true);
        invoke("REGISTER");
        Files.delete(upstreamFile("ITEM_VECTOR", vectors, ".vec"));
        assertThrows(PublicErrorException.class, () -> invoke("RUN"));
        assertEquals(0, number("SELECT count(*) FROM jobs_api_v1.build_outputs WHERE target='QUALITY_CHECK'"));
    }

    /** 强制在终态事务回滚，已提交指标在接管时仍须复核实际热榜文件。 */
    @Test void alteredHotBlocksQualityResume() throws Exception {
        smallQuality(true);
        invoke("REGISTER");
        ledger.execute("ALTER TABLE jobs_v1.build_output ADD CONSTRAINT stop_quality CHECK (target <> 'QUALITY_CHECK')");
        assertThrows(PublicErrorException.class, () -> invoke("RUN"));
        assertEquals(3, number("SELECT count(*) FROM jobs_v1.job_checkpoint WHERE step='QUALITY'"));
        ledger.execute("ALTER TABLE jobs_v1.build_output DROP CONSTRAINT stop_quality");
        var id = ledger.queryForObject("SELECT run_id FROM jobs_v1.job_run WHERE state='FAILED'", UUID.class);
        Files.write(upstreamFile("HOT", indexes, ".idx"), new byte[]{0}, java.nio.file.StandardOpenOption.APPEND);
        assertThrows(PublicErrorException.class, () -> invoke("RESUME", "--run-id=" + id, "--expected-version=2"));
        assertEquals(0, number("SELECT count(*) FROM jobs_api_v1.build_outputs WHERE target='QUALITY_CHECK'"));
    }

    @Test
    @EnabledIfSystemProperty(named = "dataset.quality.real", matches = "true")
    void realQualityChecksFrozenMovieLens() throws Exception {
        buildFrozenBge();
        prepareQuality(true);
        invoke("REGISTER");
        invoke("RUN");
        verifyMetrics(9742, 609, 610, 6298, 29, 110581);
        System.out.println("QUALITY_CHECK items=9742/9742 users=609/610 hot=6298/6298 parts=29 rows=110581");
    }

    private void pipeline(String preset, String... ids) throws Exception {
        var json = ReleaseAuditPlan.JSON.createObjectNode().put("schemaVersion", 1).put("preset", preset);
        var plans = json.putArray("plans");
        for (String id : ids) plans.add(id);
        writePlan(json);
    }

    private ObjectNode document(String id) throws Exception {
        return ReleaseAuditPlan.JSON.readValue(Files.readAllBytes(directory.resolve(id + ".json")), ObjectNode.class);
    }

    @Test void pipelinePresetsShareVerifiedRuns() throws Exception {
        var client = smallVectorPlan();
        String vector = plan;
        var json = document(vector);
        json.remove("vectorVersion");
        writePlan(json.put("schemaVersion", 1).put("pipeline", "DATASET_CHECK"));
        String check = plan;
        writePlan(json.put("schemaVersion", 3).put("pipeline", "CF_BUILD"));
        String cfPlan = plan;
        writePlan(json.put("schemaVersion", 4).put("pipeline", "INDEX_BUILD"));
        String index = plan;
        writePlan(json.deepCopy().put("schemaVersion", 5).put("pipeline", "SAMPLE_BUILD").put("dimensions", 8));
        String sample = plan;
        writePlan(json.put("schemaVersion", 6).put("pipeline", "QUALITY_CHECK")
                .put("vectorPlan", vector).put("indexPlan", index));
        String quality = plan;
        writePlan(json.put("vectorPlan", index));
        pipeline("full", check, vector, cfPlan, index, sample, plan);
        assertThrows(PublicErrorException.class, () -> invoke("PIPELINE_REGISTER_RUN"));
        assertEquals(0, number("SELECT count(*) FROM jobs_v1.plan"));
        pipeline("full", check, vector, cfPlan, index, sample, quality);
        invoke("PIPELINE_CHECK");
        assertEquals(0, number("SELECT count(*) FROM jobs_v1.plan"));
        invoke("PIPELINE_REGISTER_RUN");
        clearInvocations(client);
        pipeline("recall", check, vector, cfPlan, index);
        invoke("PIPELINE_REGISTER_RUN");
        pipeline("quality", check, vector, index, quality);
        invoke("PIPELINE_REGISTER_RUN");
        verify(client, never()).embedText(anyString());
        assertEquals(6, number("SELECT count(*) FROM jobs_v1.job_attempt"));
        assertEquals(6, number("SELECT count(*) FROM jobs_v1.build_output"));
        Files.delete(upstreamFile("ITEM_VECTOR", vectors, ".vec"));
        assertThrows(PublicErrorException.class, () -> invoke("PIPELINE_REGISTER_RUN"));
    }

    @Test void pipelineRejectsDriftBeforeWrites() throws Exception {
        load("local", null);
        String check = plan;
        var json = document(check);
        writePlan(json.put("schemaVersion", 5).put("pipeline", "SAMPLE_BUILD").put("dimensions", 8)
                .put("businessWindow", 2100));
        pipeline("ranking", check, plan);
        assertThrows(PublicErrorException.class, () -> invoke("PIPELINE_REGISTER_RUN"));
        pipeline("ranking", check, check);
        assertThrows(PublicErrorException.class, () -> invoke("PIPELINE_REGISTER_RUN"));
        assertEquals(0, number("SELECT count(*) FROM jobs_v1.plan"));
    }

    @Test void pipelineStopsBeforeSamplesOnFailure() throws Exception {
        load("local", null);
        String check = plan;
        writePlan(document(check).put("schemaVersion", 5).put("pipeline", "SAMPLE_BUILD").put("dimensions", 8));
        pipeline("ranking", check, plan);
        ledger.execute("ALTER TABLE jobs_v1.build_output ADD CONSTRAINT stop_first CHECK (target <> 'DATASET_CHECK')");
        assertThrows(PublicErrorException.class, () -> invoke("PIPELINE_REGISTER_RUN"));
        assertThrows(PublicErrorException.class, () -> invoke("PIPELINE_REGISTER_RUN"));
        assertEquals(1, number("SELECT count(*) FROM jobs_v1.job_attempt WHERE state='FAILED'"));
        assertEquals(1, number("SELECT count(*) FROM jobs_v1.plan"));
    }

    @Test void pipelineRankingCli() throws Exception {
        String external = System.getProperty("dataset.pipeline.path");
        load("local", external);
        String check = plan;
        writePlan(document(check).put("schemaVersion", 5).put("pipeline", "SAMPLE_BUILD").put("dimensions", 8));
        pipeline("ranking", check, plan);
        standalone("local", external == null ? directory.resolve("input") : Path.of(external), false, "PIPELINE_REGISTER_RUN");
        invoke("PIPELINE_REGISTER_RUN");
        assertEquals(2, number("SELECT count(*) FROM jobs_v1.job_attempt"));
        assertEquals(2, number("SELECT count(*) FROM jobs_v1.build_output"));
        if (external != null) {
            assertEquals(176, number("SELECT part_count FROM jobs_v1.build_output WHERE target='SAMPLE_BUILD'"));
            assertEquals(659662, number("SELECT rows_count FROM jobs_v1.build_output WHERE target='SAMPLE_BUILD'"));
        }
    }

    @Test void pipelineHandlerDisabledByDefault() {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.setEnvironment(new MockEnvironment());
            context.register(DatasetPipelineHandler.class);
            context.refresh();
            assertTrue(context.getBeansOfType(DatasetPipelineHandler.class).isEmpty());
            assertTrue(context.getBeansOfType(DatasetBuildJob.class).isEmpty());
        }
    }

    private int dispatch(DatasetPipelineHandler handler, String pin, int total) {
        var ctx = new XxlJobContext(1, pin, 12, 0, "", 0, total);
        XxlJobContext.setXxlJobContext(ctx);
        try {
            handler.execute();
            return ctx.getHandleCode();
        } finally {
            XxlJobContext.setXxlJobContext(null);
        }
    }

    @Test void pipelineWorkerRequiresPinnedRegisteredPlans() throws Exception {
        load("local", null);
        String check = plan;
        invoke("REGISTER");
        writePlan(document(check).put("schemaVersion", 5).put("pipeline", "SAMPLE_BUILD").put("dimensions", 8));
        String sample = plan;
        pipeline("ranking", check, sample);
        String pin = plan;
        try (var context = new AnnotationConfigApplicationContext()) {
            environment.setProperty("JOBS_PIPELINE_SHA256", pin);
            context.setEnvironment(environment);
            context.register(DatasetPipelineHandler.class);
            context.refresh();
            var handler = context.getBean(DatasetPipelineHandler.class);
            assertEquals(XxlJobContext.HANDLE_CODE_FAIL, dispatch(handler, pin, 1));
            assertEquals(1, number("SELECT count(*) FROM jobs_v1.plan"));
            plan = sample;
            invoke("REGISTER");
            assertEquals(XxlJobContext.HANDLE_CODE_FAIL, dispatch(handler, check, 1));
            assertEquals(XxlJobContext.HANDLE_CODE_FAIL, dispatch(handler, pin, 2));
            assertEquals(0, number("SELECT count(*) FROM jobs_v1.job_run"));
            assertEquals(XxlJobContext.HANDLE_CODE_SUCCESS, dispatch(handler, pin, 1));
            assertEquals(XxlJobContext.HANDLE_CODE_SUCCESS, dispatch(handler, pin, 1));
            assertEquals(2, number("SELECT count(*) FROM jobs_v1.job_attempt WHERE trigger_ref='xxl/1/12'"));
        }
    }

    /** 来源方只在隔离运行库中显式授权本次冻结批次。 */
    private void projectionPlan(String external) throws Exception {
        projectionPlan(external, 8);
    }

    private void projectionPlan(String external, int dimensions) throws Exception {
        load("local", external);
        String check = plan;
        invoke("REGISTER");
        writePlan(document(check).put("schemaVersion", 5).put("pipeline", "SAMPLE_BUILD").put("dimensions", dimensions));
        String sample = plan;
        invoke("REGISTER");
        pipeline("ranking", check, sample);
        environment.setProperty("JOBS_PIPELINE_SHA256", plan);
        environment.setProperty("JOBS_FEATURE_PLAN_SHA256", sample);
    }

    @Test void projectionBasicReadsOnlyTheSealedGeneration() throws Exception {
        projectionPlan(null, 5);
        authorizeProjection();
        try (var redis = projectionRedis()) {
            // 指向无效旧代，旧键空间也填入冲突值。五维对照必须绑定本次新代。
            redis.execInContainer("redis-cli", "set", "rec:local:active", "unavailable");
            redis.execInContainer("redis-cli", "hset", RedisKeys.itemFeature(7), "item_avg_rating", "0");
            invoke("PIPELINE_REGISTER_RUN");
            assertNotNull(generation(1));
            assertEquals("unavailable", redis.execInContainer("redis-cli", "get", "rec:local:active").getStdout().trim());
        }
    }

    private GenericContainer<?> projectionRedis() {
        var redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
        redis.start();
        environment.setProperty("DATASET_REDIS_HOST", redis.getHost());
        environment.setProperty("DATASET_REDIS_PORT", redis.getMappedPort(6379).toString());
        return redis;
    }

    @Test void projectionPinMustBeTheListedSample() throws Exception {
        projectionPlan(null);
        environment.setProperty("JOBS_FEATURE_PLAN_SHA256", plan);
        assertThrows(PublicErrorException.class, () -> invoke("PIPELINE_CHECK"));
        assertThrows(PublicErrorException.class, () -> invoke("PIPELINE_REGISTER_RUN"));
        assertEquals(0, number("SELECT count(*) FROM jobs_v1.job_attempt"));
    }

    private void authorizeProjection() {
        ledger.update("INSERT INTO jobs_v1.feature_source_head(scope,plan_id,delete_watermark) VALUES ('local',?,0)",
                environment.getRequiredProperty("JOBS_FEATURE_PLAN_SHA256"));
    }

    @Test void projectionRequiresAuthorityAndRecoversLostConfirmation() throws Exception {
        projectionPlan(null);
        try (var redis = projectionRedis()) {
            assertThrows(PublicErrorException.class, () -> invoke("PIPELINE_REGISTER_RUN"));
            assertEquals(0, number("SELECT count(*) FROM jobs_v1.feature_generation"));
            authorizeProjection();
            ledger.execute("ALTER TABLE jobs_v1.feature_generation ADD CONSTRAINT crash CHECK (state!='BACKFILLED')");
            assertThrows(DataIntegrityViolationException.class, () -> invoke("PIPELINE_REGISTER_RUN"));
            String generation = ledger.queryForObject("SELECT generation::text FROM jobs_v1.feature_generation", String.class);
            ledger.execute("ALTER TABLE jobs_v1.feature_generation DROP CONSTRAINT crash");
            var handler = new DatasetPipelineHandler(job);
            assertEquals(XxlJobContext.HANDLE_CODE_SUCCESS, dispatch(handler, plan, 1));
            assertEquals(generation, ledger.queryForObject(
                    "SELECT generation::text FROM jobs_v1.feature_generation WHERE state='BACKFILLED'", String.class));
            assertEquals(XxlJobContext.HANDLE_CODE_SUCCESS, dispatch(handler, plan, 1));
            assertEquals(1, number("SELECT count(*) FROM jobs_v1.feature_generation"));
            assertEquals(2, number("SELECT count(*) FROM jobs_v1.job_attempt"));
            assertEquals("0", redis.execInContainer("redis-cli","exists","rec:local:active").getStdout().trim());
            ledger.execute("UPDATE jobs_v1.feature_source_head SET delete_watermark=18");
            assertEquals(XxlJobContext.HANDLE_CODE_FAIL, dispatch(handler, plan, 1));
            ledger.execute("DELETE FROM jobs_v1.feature_source_head");
            assertEquals(XxlJobContext.HANDLE_CODE_FAIL, dispatch(handler, plan, 1));
        }
    }

    @Test void projectionReplacesAbandonedAttemptAndRejectsDamagedVersion() throws Exception {
        projectionPlan(null);
        authorizeProjection();
        try (var redis = projectionRedis()) {
            var handler = new DatasetPipelineHandler(job);
            ledger.execute("ALTER TABLE jobs_v1.feature_generation ADD CONSTRAINT crash CHECK (state!='BACKFILLED')");
            assertEquals(XxlJobContext.HANDLE_CODE_FAIL, dispatch(handler, plan, 1));
            ledger.execute("ALTER TABLE jobs_v1.feature_generation DROP CONSTRAINT crash");
            String old = ledger.queryForObject("SELECT generation::text FROM jobs_v1.feature_generation", String.class);
            redis.execInContainer("redis-cli","del","rec:local:" + old + ":manifest");
            assertEquals(XxlJobContext.HANDLE_CODE_FAIL, dispatch(handler, plan, 1));
            ledger.execute("UPDATE jobs_v1.feature_generation SET claim_until=clock_timestamp()-interval '1 second'");
            assertEquals(XxlJobContext.HANDLE_CODE_FAIL, dispatch(handler, plan, 1));
            assertEquals(1, number("SELECT count(*) FROM jobs_v1.feature_generation WHERE state='FAILED'"));
            assertEquals(XxlJobContext.HANDLE_CODE_SUCCESS, dispatch(handler, plan, 1));
            String fresh = ledger.queryForObject(
                    "SELECT generation::text FROM jobs_v1.feature_generation WHERE state='BACKFILLED'", String.class);
            assertNotEquals(old, fresh);
            redis.execInContainer("redis-cli","del","rec:local:" + fresh + ":manifest");
            assertEquals(XxlJobContext.HANDLE_CODE_FAIL, dispatch(handler, plan, 1));
            assertEquals(2, number("SELECT count(*) FROM jobs_v1.feature_generation"));
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "dataset.projection.path", matches = ".+")
    void projectionRealMovieLens() throws Exception {
        projectionPlan(System.getProperty("dataset.projection.path"));
        authorizeProjection();
        try (var redis = projectionRedis()) {
            invoke("PIPELINE_REGISTER_RUN");
            job.scheduled(plan, "xxl/1/12");
            assertEquals(1, number("""
                    SELECT count(*) FROM jobs_v1.feature_generation g JOIN jobs_v1.build_output b USING(run_id)
                    WHERE g.state='BACKFILLED' AND g.source_sha=b.manifest_sha AND b.target='SAMPLE_BUILD'
                      AND g.cutoff_ms=1537799250000 AND g.delete_watermark=0 AND g.expires_at>clock_timestamp()
                    """));
            assertEquals("0", redis.execInContainer("redis-cli","exists","rec:local:active").getStdout().trim());
        }
    }

    @Test void revisionsRemoveContributionsAndCorrectBeforeSealing() throws Exception {
        projectionPlan(null);
        authorizeProjection();
        String dataset = document(environment.getRequiredProperty("JOBS_FEATURE_PLAN_SHA256")).get("datasetId").asText();
        ledger.update("""
                INSERT INTO feature_source_v1.revision VALUES
                ('local',1,'USER',1,1900000,1900000,NULL,NULL),
                ('local',2,'ITEM',3,1950000,1950000,NULL,NULL),
                ('local',3,'RATING',1,2000000,2000000,?,9),
                ('local',4,'RATING',3,1950000,2000000,?,10),
                ('local',5,'RATING',1,2000000,2000001,?,1)
                """, dataset, dataset, dataset);
        // 跨过 2048 条分页边界。较晚修订不得缩短已有删除上界，最后一条订正必须生效。
        ledger.execute("""
                INSERT INTO feature_source_v1.revision
                SELECT 'local',i,'USER',1,1000,2000000,NULL,NULL FROM generate_series(6,2048) i
                """);
        ledger.update("INSERT INTO feature_source_v1.revision VALUES ('local',2049,'RATING',1,2000000,2000000,?,10)", dataset);
        ledger.execute("UPDATE jobs_v1.feature_source_head SET delete_watermark=2049");
        try (var redis = projectionRedis()) {
            invoke("PIPELINE_REGISTER_RUN");
            String generation = ledger.queryForObject("""
                    SELECT generation::text FROM jobs_v1.feature_generation
                    WHERE state='BACKFILLED' AND delete_watermark=2049
                    """, String.class);
            String prefix = "rec:local:" + generation + ":";
            assertEquals("0", redis.execInContainer("redis-cli", "exists", prefix + RedisKeys.userFeature(1),
                    prefix + RedisKeys.itemFeature(3), "rec:local:active").getStdout().trim());
            assertEquals("5.0", redis.execInContainer("redis-cli", "hget", prefix + RedisKeys.itemFeature(7),
                    "item_avg_rating").getStdout().trim());
            assertEquals("5.0", redis.execInContainer("redis-cli", "hget", prefix + RedisKeys.userFeature(2),
                    "user_avg_rating").getStdout().trim());
            assertEquals("7", redis.execInContainer("redis-cli", "zrange", prefix + RedisKeys.HOT_RECALL,
                    "0", "-1").getStdout().trim());
            assertEquals("5", redis.execInContainer("redis-cli", "zscore", prefix + RedisKeys.HOT_RECALL,
                    "7").getStdout().trim());
            job.scheduled(plan, "xxl/1/12");
            ledger.execute("INSERT INTO feature_source_v1.revision VALUES ('local',2050,'ITEM',7,2000000,2000000,NULL,NULL)");
            assertThrows(PublicErrorException.class, () -> job.scheduled(plan, "xxl/1/13"));
            ledger.execute("UPDATE jobs_v1.feature_source_head SET delete_watermark=2050");
            assertThrows(PublicErrorException.class, () -> job.scheduled(plan, "xxl/1/14"));
            assertEquals(1, number("SELECT count(*) FROM jobs_v1.feature_generation"));
        }
    }

    @Test void revisionReplayRejectsDeletedItemAndOrphanUserKeys() throws Exception {
        projectionPlan(null);
        authorizeProjection();
        // 物品 3 的删除同时移除用户 1 的最后一次评分，用户 2 仍保留对物品 7 的评分。
        ledger.execute("INSERT INTO feature_source_v1.revision VALUES ('local',1,'ITEM',3,1950000,1950000,NULL,NULL)");
        // 超过一页无匹配的删除请求也必须覆盖，避免漏查尾页。
        ledger.execute("INSERT INTO feature_source_v1.revision SELECT 'local',i,'USER',100+i,1950000,1950000,NULL,NULL FROM generate_series(2,140) i");
        ledger.execute("UPDATE jobs_v1.feature_source_head SET delete_watermark=140");
        try (var redis = projectionRedis()) {
            invoke("PIPELINE_REGISTER_RUN");
            var generation = ledger.queryForObject("SELECT generation::text FROM jobs_v1.feature_generation WHERE state='BACKFILLED'", String.class);
            String prefix = "rec:local:" + generation + ":";
            int attempt = 30;
            for (String deleted : java.util.List.of(RedisKeys.itemFeature(3), RedisKeys.userFeature(1), RedisKeys.userFeature(240))) {
                String key = prefix + deleted;
                assertEquals("1", redis.execInContainer("redis-cli", "hset", key, "stale", "1").getStdout().trim());
                String trigger = "xxl/1/" + attempt++;
                assertThrows(PublicErrorException.class, () -> job.scheduled(plan, trigger));
                // 复验只读，不擅自清理损坏的版本，也不能切换线上指针。
                assertEquals("1", redis.execInContainer("redis-cli", "del", key).getStdout().trim());
                job.scheduled(plan, "xxl/1/" + attempt++);
            }
            assertEquals("0", redis.execInContainer("redis-cli", "exists", "rec:local:active").getStdout().trim());
            assertEquals(1, number("SELECT count(*) FROM jobs_v1.feature_generation"));
        }
    }

    /** 新计划须先登记，再由隔离来源方重新授权，既有样本计划和基代保持不变。 */
    private void nextProjection(String check, int revision, String base, long from, long until) throws Exception {
        var next = document(check).put("schemaVersion", base == null ? 5 : 7)
                .put("pipeline", "SAMPLE_BUILD").put("dimensions", 8).put("revision", revision);
        if (base != null) next.put("baseRelease", "local:" + base).put("fromOffset", from).put("toOffset", until);
        writePlan(next);
        invoke("REGISTER");
        var sample = plan;
        ledger.update("UPDATE jobs_v1.feature_source_head SET plan_id=?,delete_watermark=? WHERE scope='local'", sample, until - 1);
        pipeline("ranking", check, sample);
        environment.setProperty("JOBS_PIPELINE_SHA256", plan);
        environment.setProperty("JOBS_FEATURE_PLAN_SHA256", sample);
    }

    private String generation(int revision) {
        return ledger.queryForObject("""
                SELECT g.generation::text FROM jobs_v1.feature_generation g
                JOIN jobs_api_v1.build_outputs b USING(run_id) JOIN jobs_v1.plan p ON p.plan_id=b.plan_id
                WHERE p.revision=? AND g.state='BACKFILLED'
                """, String.class, revision);
    }

    @Test
    @EnabledIfSystemProperty(named = "dataset.projection.path", matches = ".+")
    void incrementalMovieLensMatchesIndependentFullGeneration() throws Exception {
        projectionPlan(System.getProperty("dataset.projection.path"));
        var check = document(plan).get("plans").get(0).asText();
        var dataset = document(check).get("datasetId").asText();
        authorizeProjection();
        try (var redis = projectionRedis()) {
            invoke("PIPELINE_REGISTER_RUN");
            long time = source.queryForObject("SELECT event_seconds*1000::bigint FROM training_v1.published_rating WHERE dataset_id=? AND row_no=1",
                    Long.class, dataset);
            ledger.update("INSERT INTO feature_source_v1.revision VALUES ('local',1,'RATING',1,?,?,?,2)", time, time, dataset);
            nextProjection(check, 2, generation(1), 1, 2);
            invoke("PIPELINE_REGISTER_RUN");
            nextProjection(check, 3, null, 0, 2);
            invoke("PIPELINE_REGISTER_RUN");
            var original = redis.execInContainer("redis-cli","get","rec:local:"+generation(1)+":manifest").getStdout();
            var delta = redis.execInContainer("redis-cli","get","rec:local:"+generation(2)+":manifest").getStdout();
            var full = redis.execInContainer("redis-cli","get","rec:local:"+generation(3)+":manifest").getStdout();
            assertTrue(delta.startsWith("v2|" + dataset + "|1537799250|100836|9724|610|"));
            assertNotEquals(original, delta);
            assertEquals(full, delta);
            assertEquals("0", redis.execInContainer("redis-cli","exists","rec:local:active").getStdout().trim());
        }
    }

    @Test void incrementalRatingsMatchFullAndRecoverAfterSealing() throws Exception {
        projectionPlan(null);
        authorizeProjection();
        var check = document(plan).get("plans").get(0).asText();
        var dataset = document(check).get("datasetId").asText();
        try (var redis = projectionRedis()) {
            invoke("PIPELINE_REGISTER_RUN");
            String original = generation(1);
            String old = "rec:local:" + original + ":";
            ledger.update("INSERT INTO feature_source_v1.revision VALUES ('local',1,'RATING',1,2000000,2000000,?,10)", dataset);
            nextProjection(check, 2, original, 1, 2);
            // 保留旧榜和清单，篡改一个未变片也必须在领取前拒绝。
            String unchanged = old + RedisKeys.userFeature(1);
            redis.execInContainer("redis-cli","hset",unchanged,"extra","bad");
            assertThrows(PublicErrorException.class, () -> invoke("PIPELINE_REGISTER_RUN"));
            assertEquals(1, number("SELECT count(*) FROM jobs_v1.feature_generation"));
            redis.execInContainer("redis-cli","hdel",unchanged,"extra");
            ledger.execute("ALTER TABLE jobs_v1.feature_generation ADD CONSTRAINT crash CHECK (delete_watermark=0 OR state!='BACKFILLED')");
            assertThrows(DataIntegrityViolationException.class, () -> invoke("PIPELINE_REGISTER_RUN"));
            ledger.execute("ALTER TABLE jobs_v1.feature_generation DROP CONSTRAINT crash");
            job.scheduled(plan, "xxl/1/40");
            String corrected = generation(2);
            assertEquals("4.5", redis.execInContainer("redis-cli","zscore",old + RedisKeys.HOT_RECALL,"7").getStdout().trim());
            assertEquals("5", redis.execInContainer("redis-cli","zscore","rec:local:"+corrected+":"+RedisKeys.HOT_RECALL,"7").getStdout().trim());
            // 删除使物品侧最大计数从 2 降至 1，未直接命中的物品 7 也必须重新归一化。
            ledger.execute("INSERT INTO feature_source_v1.revision VALUES ('local',2,'USER',1,1900000,1900000,NULL,NULL)");
            nextProjection(check, 3, corrected, 2, 3);
            invoke("PIPELINE_REGISTER_RUN");
            job.scheduled(plan, "xxl/1/41");
            String delta = "rec:local:" + generation(3) + ":";
            assertEquals("0", redis.execInContainer("redis-cli","exists",delta+RedisKeys.userFeature(1)).getStdout().trim());
            assertEquals("1.0", redis.execInContainer("redis-cli","hget",delta+RedisKeys.itemFeature(7),"item_pop_norm").getStdout().trim());
            nextProjection(check, 4, null, 0, 3);
            invoke("PIPELINE_REGISTER_RUN");
            String full = "rec:local:" + generation(4) + ":";
            assertEquals(redis.execInContainer("redis-cli","get",full+"manifest").getStdout(),
                    redis.execInContainer("redis-cli","get",delta+"manifest").getStdout());
            assertEquals(4, number("SELECT count(*) FROM jobs_v1.feature_generation"));
            assertEquals("0", redis.execInContainer("redis-cli","exists","rec:local:active").getStdout().trim());
        }
    }

    @Test void revisionGapsMutationsAndWrongTargetsFailClosed() throws Exception {
        projectionPlan(null);
        authorizeProjection();
        ledger.execute("INSERT INTO feature_source_v1.revision VALUES ('local',2,'USER',1,1000,1000,NULL,NULL)");
        ledger.execute("UPDATE jobs_v1.feature_source_head SET delete_watermark=2");
        assertEquals(0, number("SELECT count(*) FROM jobs_api_v1.feature_source_ready"));
        assertThrows(org.springframework.dao.DataAccessException.class,
                () -> ledger.execute("DELETE FROM feature_source_v1.revision"));
        assertThrows(org.springframework.dao.DataAccessException.class,
                () -> ledger.execute("UPDATE feature_source_v1.revision SET event_ms=999"));
        String dataset = document(environment.getRequiredProperty("JOBS_FEATURE_PLAN_SHA256")).get("datasetId").asText();
        ledger.update("INSERT INTO feature_source_v1.revision VALUES ('local',1,'RATING',1,1000,1000,?,7)", dataset);
        assertEquals(1, number("SELECT count(*) FROM jobs_api_v1.feature_source_ready"));
        assertThrows(PublicErrorException.class, () -> invoke("PIPELINE_REGISTER_RUN"));
        assertEquals(0, number("SELECT count(*) FROM jobs_v1.feature_generation"));
    }
}
