package com.recsys.offline;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

/** 独占训练库验证断点、同号并发、发布隔离及旧场景保护。 */
@Testcontainers
class DatasetImportPostgresTest {
    @Container static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @TempDir Path input;
    private JdbcTemplate db;
    private DatasetImportJob job;
    private DatasetPreflightJob preflight;
    private String id;

    @BeforeEach void prepare() throws Exception {
        var source = new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
        db = new JdbcTemplate(source);
        db.execute("DROP SCHEMA IF EXISTS training_v1 CASCADE");
        new ResourceDatabasePopulator(new ClassPathResource("db/dataset/V001__dataset.sql")).execute(source);
        db.execute("CREATE TABLE IF NOT EXISTS public.user_behavior AS SELECT 42 AS user_id");
        Files.writeString(input.resolve("movies.csv"), "movieId,title,genres\n7,\"A, B\",Drama\n");
        var rows = new StringBuilder("userId,movieId,rating,timestamp\n");
        for (int n = 1; n <= 1001; n++) rows.append(n).append(",7,4.5,").append(2000 - n).append('\n');
        Files.writeString(input.resolve("ratings.csv"), rows);
        preflight = new DatasetPreflightJob(input.toString());
        id = preflight.inspect(2000).digest();
        job = new DatasetImportJob(preflight, PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
    }

    private void run(String version) throws Exception {
        job.run(new DefaultApplicationArguments("--cutoff-seconds=2000", "--dataset-id=" + version));
    }

    private int number(String sql) {
        return db.queryForObject(sql, Integer.class);
    }

    @Test void failedCheckpointRollsBackRowsAndResumePublishesOnce() throws Exception {
        db.execute("ALTER TABLE training_v1.dataset_batch ADD CONSTRAINT fail_step CHECK (committed <= 1001)");
        assertThrows(DataIntegrityViolationException.class, () -> run(id));
        assertEquals(1001, number("SELECT committed FROM training_v1.dataset_batch"));
        assertEquals(1000, number("SELECT count(*) FROM training_v1.rating"));
        assertEquals(0, number("SELECT count(*) FROM training_v1.published_movie"));
        assertEquals(0, number("SELECT count(*) FROM training_v1.published_rating"));
        db.execute("ALTER TABLE training_v1.dataset_batch DROP CONSTRAINT fail_step");
        run(id);
        var published = db.queryForObject("SELECT published_at::text FROM training_v1.dataset_batch", String.class);
        run(id);
        assertEquals(published, db.queryForObject("SELECT published_at::text FROM training_v1.dataset_batch", String.class));
        assertEquals(1001, number("SELECT count(*) FROM training_v1.published_rating WHERE rating=4.5"));
        assertEquals(1, number("SELECT count(*) FROM training_v1.published_movie WHERE title='A, B'"));
        assertEquals(42, number("SELECT user_id FROM public.user_behavior"));
    }

    @Test void wrongStagedValueBlocksPublishEvenWithMatchingCount() throws Exception {
        db.execute("ALTER TABLE training_v1.dataset_batch ADD CONSTRAINT fail_publish CHECK (state='STAGING')");
        assertThrows(DataIntegrityViolationException.class, () -> run(id));
        db.execute("ALTER TABLE training_v1.dataset_batch DROP CONSTRAINT fail_publish");
        db.execute("UPDATE training_v1.rating SET half_stars=1 WHERE row_no=1");
        assertEquals(ErrorCode.JOB_STATUS_INVALID, assertThrows(PublicErrorException.class, () -> run(id)).errorCode());
        assertEquals(0, number("SELECT count(*) FROM training_v1.published_rating"));
    }

    @Test void concurrentReplayAndNewVersionStayIndependent() throws Exception {
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> { run(id); return true; });
            var b = pool.submit(() -> { run(id); return true; });
            assertTrue(a.get(30, TimeUnit.SECONDS));
            assertTrue(b.get(30, TimeUnit.SECONDS));
        }
        Files.writeString(input.resolve("ratings.csv"), "userId,movieId,rating,timestamp\n1,7,2,1000\n");
        assertEquals(ErrorCode.JOB_INPUT_INVALID, assertThrows(PublicErrorException.class, () -> run(id)).errorCode());
        assertEquals(1, number("SELECT count(*) FROM training_v1.dataset_batch"));
        run(preflight.inspect(2000).digest());
        assertEquals(2, number("SELECT count(*) FROM training_v1.dataset_batch WHERE state='PUBLISHED'"));
        assertEquals(1001, number("SELECT count(*) FROM training_v1.published_rating WHERE rating=4.5"));
        assertEquals(1, number("SELECT count(*) FROM training_v1.published_rating WHERE rating=2"));
    }

    @Test void isolatedCliAndMissingConfiguration() {
        assertThrows(PublicErrorException.class, () -> new DatasetImportJob(preflight, "", "", ""));
        assertThrows(PublicErrorException.class, () -> OfflineApplication.main(
                new String[]{"--job=dataset-import","--job=import-behavior"}));
        OfflineApplication.main(new String[]{"--job=dataset-import","--dataset-id=" + id,
                "--cutoff-seconds=2000","--recsys.offline.movielens-path=" + input,
                "--DATASET_JDBC_URL=" + PG.getJdbcUrl(), "--DATASET_DB_USER=" + PG.getUsername(),
                "--DATASET_DB_PASSWORD=" + PG.getPassword()});
        assertEquals(1001, number("SELECT count(*) FROM training_v1.published_rating"));
    }
}
