package com.recsys.offline;

import com.recsys.offline.persistence.mapper.dataset.DatasetVectorMapper;
import com.recsys.persistence.spring.SpringSqlSessions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 显式本地模型验收。隔离 pgvector 验证配额、重入、同空间最近邻和无历史用户。 */
@Testcontainers
class DatasetVectorsIT {
    @Container static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres"));
    @TempDir Path directory;

    @Test void resumeThenPublishAndQueryOnlyPinnedSpace() throws Exception {
        var source = new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
        new ResourceDatabasePopulator(new ClassPathResource("db/dataset/V001__dataset.sql"),
                new ClassPathResource("db/dataset/V002__vectors.sql")).execute(source);
        Files.writeString(directory.resolve("movies.csv"),
                "movieId,title,genres\n1,Space flight,Sci-Fi\n2,Garden plants,Documentary\n3,Moon landing,Sci-Fi\n");
        Files.writeString(directory.resolve("ratings.csv"),
                "userId,movieId,rating,timestamp\n1,1,5,100\n1,2,2,90\n2,3,4,101\n");
        var check = new DatasetPreflightJob(directory.toString());
        String dataset = check.inspect(101).digest();
        new DatasetImportJob(check, PG.getJdbcUrl(), PG.getUsername(), PG.getPassword()).run(
                new DefaultApplicationArguments("--dataset-id=" + dataset, "--cutoff-seconds=101"));
        var mapper = new SqlSessionTemplate(SpringSqlSessions.create(source,
                "classpath*:mapper/offline/dataset/*.xml")).getMapper(DatasetVectorMapper.class);
        var jdbc = new JdbcTemplate(source);
        run(dataset, 1);
        String id = jdbc.queryForObject("SELECT version FROM training_v1.vector_release", String.class);
        assertEquals(new DatasetVectorMapper.Counts(3, 1, 1, 0, false), mapper.counts(id));
        assertTrue(mapper.nearest(id, 1, 3).isEmpty());
        var first = jdbc.queryForObject("SELECT created_at FROM training_v1.item_vector_v2 WHERE item_id=1",
                java.sql.Timestamp.class);
        run(dataset, 2);
        assertEquals(new DatasetVectorMapper.Counts(3, 3, 1, 1, true), mapper.counts(id));
        assertEquals(first, jdbc.queryForObject("SELECT created_at FROM training_v1.item_vector_v2 WHERE item_id=1",
                java.sql.Timestamp.class));
        assertEquals(List.of(1L), mapper.nearest(id, 1, 1));
        assertTrue(mapper.nearest(id, 2, 3).isEmpty());
        assertTrue(mapper.nearest("wrong", 1, 3).isEmpty());
        assertEquals(0, mapper.start(new DatasetVectorMapper.Release("0".repeat(64), dataset, "demo", 100)));
    }

    private static void run(String dataset, int limit) {
        OfflineApplication.main(new String[]{"--job=dataset-vectors", "--scope=demo", "--item-budget=" + limit,
                "--dataset-id=" + dataset, "--cutoff-seconds=100", "--recsys.embedding.provider=local",
                "--DATASET_JDBC_URL=" + PG.getJdbcUrl(), "--DATASET_DB_USER=" + PG.getUsername(),
                "--DATASET_DB_PASSWORD=" + PG.getPassword()});
    }
}
