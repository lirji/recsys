package com.recsys.offline;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.persistence.mapper.jobs.JobRunMapper.Step;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.function.Executable;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 只在一次性 PostgreSQL 中破坏已发布数据，验证同计数漂移、隐藏多行与发布状态。 */
@Testcontainers
class DatasetCheckSourcePostgresTest {
    @Container static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @TempDir Path input;
    private DriverManagerDataSource source;
    private JdbcTemplate jdbc;

    @BeforeEach void prepare() {
        source = new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
        jdbc = new JdbcTemplate(source);
        jdbc.execute("DROP SCHEMA IF EXISTS training_v1 CASCADE");
        new ResourceDatabasePopulator(new ClassPathResource("db/dataset/V001__dataset.sql")).execute(source);
    }

    private DatasetPreflightJob.Snapshot publish(String movies, String ratings) throws Exception {
        Files.writeString(input.resolve("movies.csv"), "movieId,title,genres\n" + movies);
        Files.writeString(input.resolve("ratings.csv"), "userId,movieId,rating,timestamp\n" + ratings);
        var preflight = new DatasetPreflightJob(input.toString());
        var snapshot = preflight.snapshot(2000);
        new DatasetImportJob(preflight, PG.getJdbcUrl(), PG.getUsername(), PG.getPassword())
                .run(new DefaultApplicationArguments("--cutoff-seconds=2000", "--dataset-id=" + snapshot.summary().digest()));
        return snapshot;
    }

    private static void invalid(Executable call) {
        assertEquals(ErrorCode.JOB_INPUT_INVALID, assertThrows(PublicErrorException.class, call).errorCode());
    }

    @Test void sparseUnorderedIdsKeepWholeUsersAndNoSamplesInEvidence() throws Exception {
        var movies = new StringBuilder(Long.MAX_VALUE + ",Private,Drama\n");
        var ratings = new StringBuilder(Long.MAX_VALUE + "," + Long.MAX_VALUE + ",5,2000\n");
        for (int i = 4097; i >= 1; i--) {
            movies.append(2 * i).append(",Private,Drama\n");
            ratings.append(i < 4096 ? i : 987654321L).append(',').append(2 * i).append(",3.5,1000\n");
        }
        var snapshot = publish(movies.toString(), ratings.toString());
        var check = new DatasetCheckSource(source, snapshot, 2000);
        assertEquals(List.of(new Step("CATALOG_CHECK", 2), new Step("BEHAVIOR_CHECK", 2)), check.steps());
        var replay = new DatasetCheckSource(source, snapshot, 2000);
        for (var step : check.steps()) {
            int split = step.step().equals("CATALOG_CHECK") ? 4096 : 4097;
            for (int i = 0; i < step.parts(); i++) {
                String evidence = check.compute(step.step(), i);
                assertEquals(evidence, replay.compute(step.step(), i));
                var json = ReleaseAuditPlan.JSON.readTree(evidence);
                assertEquals(i == 0 ? split : 4098 - split, json.get("rows").intValue());
                assertEquals(snapshot.summary().digest(), json.get("inputSha").textValue());
                assertTrue(json.get("partSha").textValue().matches("[a-f0-9]{64}"));
                assertFalse(evidence.contains("Private"));
                assertFalse(evidence.contains("987654321"));
            }
        }
        assertThrows(PublicErrorException.class, () -> check.compute("BEHAVIOR_CHECK", 2));
    }

    @Test void rejectsChangedValuesMissingRowsAndUnpublishedHeader() throws Exception {
        var snapshot = publish("7,A,Drama\n", "9,7,4.5,1999\n");
        var check = new DatasetCheckSource(source, snapshot, 2000);
        invalid(() -> new DatasetCheckSource(source, snapshot, 2001));
        jdbc.update("UPDATE training_v1.movie SET title='wrong'");
        invalid(() -> check.compute("CATALOG_CHECK", 0));
        jdbc.update("UPDATE training_v1.rating SET event_seconds=2001");
        invalid(() -> check.compute("BEHAVIOR_CHECK", 0));
        jdbc.update("UPDATE training_v1.dataset_batch SET state='STAGING',published_at=NULL");
        invalid(() -> new DatasetCheckSource(source, snapshot, 2000));
        jdbc.update("UPDATE training_v1.dataset_batch SET state='PUBLISHED',published_at=now()");
        jdbc.update("DELETE FROM training_v1.rating");
        invalid(() -> new DatasetCheckSource(source, snapshot, 2000));
    }

    @Test void extraPhysicalRowsCannotHideBehindPublishedView() throws Exception {
        var snapshot = publish("7,A,Drama\n", "9,7,4.5,1999\n");
        var check = new DatasetCheckSource(source, snapshot, 2000);
        jdbc.update("INSERT INTO training_v1.movie SELECT dataset_id,2,1,'Extra','Drama' FROM training_v1.dataset_batch");
        invalid(() -> new DatasetCheckSource(source, snapshot, 2000));
        invalid(() -> check.compute("CATALOG_CHECK", 0));
    }
}
