package com.recsys.offline;

import com.recsys.common.embedding.VectorRevision;
import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.persistence.mapper.dataset.DatasetMapper.Movie;
import com.recsys.offline.persistence.mapper.dataset.DatasetVectorMapper;
import com.recsys.persistence.spring.SpringSqlSessions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class OpenAiVectorsJobTest {
    @TempDir Path directory;

    @Test void rejectUnapprovedInputsBeforeCallingProvider() throws Exception {
        var job = new OpenAiVectorsJob(new MockEnvironment().withProperty("recsys.offline.movielens-path", directory.toString()));
        Files.writeString(directory.resolve("movies.csv"), "movieId,title,genres\n1,Private,Comedy\n");
        Files.writeString(directory.resolve("ratings.csv"), "userId,movieId,rating,timestamp\n1,1,5,100\n");
        for (String option : List.of("--item-budget=1", "--item-budget=0", "--item-budget=9743", "--text=sample")) {
            assertThrows(PublicErrorException.class, () -> job.run(new DefaultApplicationArguments(
                    "--job=catalog-openai-vectors", "--scope=lab", option)));
        }
    }

    @Test void onlyVerifiedTitlesLeaveTheJobAndResumeSkipsCommittedItems() throws Exception {
        try (var pg = new PostgreSQLContainer<>(DockerImageName.parse("pgvector/pgvector:pg16")
                .asCompatibleSubstituteFor("postgres"))) {
            pg.start();
            var source = new DriverManagerDataSource(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
            new ResourceDatabasePopulator(new ClassPathResource("db/dataset/V001__dataset.sql"),
                    new ClassPathResource("db/dataset/V002__vectors.sql"),
                    new ClassPathResource("db/dataset/V004__vector_status.sql")).execute(source);
            Files.writeString(directory.resolve("movies.csv"), "movieId,title,genres\n1,Space,Sci-Fi|Drama\n2,Tree,Nature\n");
            Files.writeString(directory.resolve("ratings.csv"), "userId,movieId,rating,timestamp\n7,1,5,100\n8,2,2,99\n");
            var check = new DatasetPreflightJob(directory.toString());
            var data = check.snapshot(100);
            var revision = new VectorRevision("lab", data.summary().digest(), 100, "a".repeat(64));
            new DatasetImportJob(check, pg.getJdbcUrl(), pg.getUsername(), pg.getPassword()).run(
                    new DefaultApplicationArguments("--dataset-id=" + revision.dataset(), "--cutoff-seconds=100"));
            var sql = SpringSqlSessions.postgres(SpringSqlSessions.create(source,
                    "classpath*:mapper/offline/dataset/*.xml")).getMapper(DatasetVectorMapper.class);
            var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
            var jdbc = new JdbcTemplate(source);
            var movies = Map.of(1L, data.movies().getFirst(), 2L, data.movies().getLast());
            var bad = Map.of(1L, new Movie(1, 1, "foreign", "X"), 2L, movies.get(2L));
            assertThrows(PublicErrorException.class, () -> OpenAiVectorsJob.build(sql, tx, revision, bad, 1,
                    texts -> fail("未验证的影片不得发送")));
            assertThrows(PublicErrorException.class, () -> OpenAiVectorsJob.build(sql, tx, revision, movies, 1,
                    texts -> List.of(new float[768])));
            var vector = new float[768];
            vector[0] = 1;
            OpenAiVectorsJob.build(sql, tx, revision, movies, 1, texts -> {
                assertEquals(List.of("Space Sci-Fi Drama"), texts);
                return List.of(vector);
            });
            String status = "select vector_status_v1.has_profile(?,?)";
            assertNull(jdbc.queryForObject(status, Boolean.class, revision.version(), 7));
            OpenAiVectorsJob.build(sql, tx, revision, movies, 2, texts -> {
                assertEquals(List.of("Tree Nature"), texts);
                return List.of(vector);
            });
            assertTrue(jdbc.queryForObject(status, Boolean.class, revision.version(), 7));
            assertFalse(jdbc.queryForObject(status, Boolean.class, revision.version(), 8));
            assertNull(jdbc.queryForObject(status, Boolean.class, "other", 7));
            OpenAiVectorsJob.build(sql, tx, revision, movies, 1, texts -> fail("已发布版本不应再次计费"));
        }
    }
}
