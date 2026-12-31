package com.recsys.offline;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.recsys.common.embedding.VectorRevision;
import com.recsys.embedding.EmbeddingProperties;
import com.recsys.embedding.LocalBgeEmbeddingClient;
import com.recsys.common.error.PublicErrorException;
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
    private String plan;
    private Path vectors;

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
        ledger.execute("DROP SCHEMA IF EXISTS jobs_api_v1,jobs_v1 CASCADE");
        new ResourceDatabasePopulator(new ClassPathResource("db/dataset/V001__dataset.sql")).execute(training);
        new ResourceDatabasePopulator(new ClassPathResource("db/jobs/V001__job_run.sql"),
                new ClassPathResource("db/jobs/V002__quality.sql"),
                new ClassPathResource("db/jobs/V003__console_contract.sql"),
                new ClassPathResource("db/jobs/V004__build_output.sql"),
                new ClassPathResource("db/jobs/V005__vector_build.sql")).execute(jobs);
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
        job = new DatasetBuildJob(new MockEnvironment()
                .withProperty("JOBS_VECTOR_DIR", vectors.toString())
                .withProperty("JOBS_SCOPE", workerScope).withProperty("JOBS_PLAN_DIR", directory.toString())
                .withProperty("JOBS_JDBC_URL", PG.getJdbcUrl().replace("/dataset_source", "/build_ledger"))
                .withProperty("JOBS_DB_USER", PG.getUsername()).withProperty("JOBS_DB_PASSWORD", PG.getPassword())
                .withProperty("DATASET_JDBC_URL", PG.getJdbcUrl()).withProperty("DATASET_DB_USER", PG.getUsername())
                .withProperty("DATASET_DB_PASSWORD", PG.getPassword())
                .withProperty("recsys.offline.movielens-path", input.toString()));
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
        var cli = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-XX:ActiveProcessorCount=2", "-cp", System.getProperty("surefire.test.class.path",
                System.getProperty("java.class.path")), OfflineApplication.class.getName(),
                "--job=dataset-build", "--action=REGISTER", "--plan-sha256=" + plan);
        var env = cli.environment();
        env.clear();
        env.put("JOBS_SCOPE", scope);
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
        var process = cli.directory(directory.toFile()).redirectErrorStream(true)
                .redirectOutput(directory.resolve("cli.log").toFile()).start();
        try {
            assertTrue(process.waitFor(60, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(0, process.exitValue());
            assertEquals(plan, ledger.queryForObject("SELECT plan_id FROM jobs_v1.plan", String.class));
            assertEquals(0, number("SELECT count(*) FROM jobs_v1.job_run"));
        } finally {
            if (process.isAlive()) process.destroyForcibly();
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
        json.put("schemaVersion", 2).put("pipeline", "VECTOR_BUILD").put("vectorVersion", version);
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
        String run = failAtCommit(4);
        String sha = ledger.queryForObject(
                "SELECT payload::jsonb->>'partSha' FROM jobs_v1.job_checkpoint WHERE step=? AND part=0", String.class, step);
        Path file = vectors.resolve(plan + "-" + step + "-0-" + sha + ".vec");
        if (delete) {
            Files.delete(file);
        } else {
            var bytes = Files.readAllBytes(file);
            bytes[bytes.length - 1] ^= 1;
            Files.write(file, bytes);
        }
        assertThrows(PublicErrorException.class, () -> invoke("RESUME", run, "--expected-version=2"));
        verify(client, times(2)).embedText(anyString());
        assertEquals(0, number("SELECT count(*) FROM jobs_v1.build_output"));
        assertEquals(4, number("SELECT count(*) FROM jobs_v1.job_checkpoint WHERE fence=1"));
    }

    /** 仅显式开启时加载宿主 BGE。训练源、运行账、分片目录均为测试独占。 */
    @Test
    @EnabledIfSystemProperty(named = "dataset.vector.real", matches = "true")
    void realLocalBgeBuildsFrozenMovieLens() throws Exception {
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
}
