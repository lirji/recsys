package com.recsys.offline;

import com.recsys.common.error.PublicErrorException;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.DefaultApplicationArguments;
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
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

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
                new ClassPathResource("db/jobs/V004__build_output.sql")).execute(jobs);
    }

    /** 外部目录仅供读取，测试计划与小样本始终在临时目录中生成。 */
    private DatasetPreflightJob.Summary load(String scope, String external) throws Exception {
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
        job = new DatasetBuildJob(new MockEnvironment()
                .withProperty("JOBS_SCOPE", "local").withProperty("JOBS_PLAN_DIR", directory.toString())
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
        var cli = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-XX:ActiveProcessorCount=2", "-cp", System.getProperty("surefire.test.class.path",
                System.getProperty("java.class.path")), OfflineApplication.class.getName(),
                "--job=dataset-build", "--action=REGISTER", "--plan-sha256=" + plan);
        var env = cli.environment();
        env.clear();
        env.put("JOBS_SCOPE", "local");
        env.put("JOBS_PLAN_DIR", directory.toString());
        env.put("JOBS_JDBC_URL", PG.getJdbcUrl().replace("/dataset_source", "/build_ledger"));
        env.put("DATASET_JDBC_URL", PG.getJdbcUrl());
        for (String name : List.of("JOBS", "DATASET")) {
            env.put(name + "_DB_USER", PG.getUsername());
            env.put(name + "_DB_PASSWORD", PG.getPassword());
        }
        env.put("MOVIELENS_PATH", directory.resolve("input").toString());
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
        invoke("REGISTER");
        ledger.execute("ALTER TABLE jobs_v1.job_run ADD CONSTRAINT fail_finish CHECK (state <> 'SUCCEEDED')");
        assertThrows(PublicErrorException.class, () -> invoke("RUN"));
        assertEquals(0, number("SELECT count(*) FROM jobs_v1.build_output"));
        assertEquals(0, number("SELECT count(*) FROM jobs_api_v1.build_outputs"));
        assertEquals(2, number("SELECT count(*) FROM jobs_v1.job_checkpoint WHERE fence=1"));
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
}
