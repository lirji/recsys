package com.recsys.offline;

import org.postgresql.PGConnection;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 隔离样本探针。保留不同事件号的所有评分，真实导入器仍拒绝污染 MovieLens 的重复行。 */
public final class DatasetBehaviorProbe {
    private DatasetBehaviorProbe() {}

    /** 参数为新副本的 business 目录、独占输出目录、同步侧提供的有序全列摘要。 */
    public static void main(String[] args) throws Exception {
        Path source = Path.of(args[0]);
        Path output = Files.createDirectory(Path.of(args[1]));
        String digest = args[2];
        var manifest = ReleaseAuditPlan.JSON.readTree(source.resolve("manifest.json").toFile());
        long cutoff = Instant.parse(manifest.required("anchor_utc").asText()).getEpochSecond();
        byte[] items = Files.readAllBytes(source.resolve("item.csv"));
        String dataset = JobRunService.hash(("parallel-v1/" + digest + "/" + JobRunService.hash(items)
                + "/" + cutoff).getBytes(StandardCharsets.UTF_8));
        try (var pg = new PostgreSQLContainer<>("postgres:16-alpine");
             var redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379)) {
            pg.start();
            redis.start();
            var db = new DriverManagerDataSource(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
            var jdbc = new JdbcTemplate(db);
            // 仅在测试库构造两个只读视图。测试输入与正式训练库、修订账、活动指针完全隔离。
            jdbc.execute("""
                    CREATE SCHEMA training_v1;
                    CREATE TABLE catalog(item_id bigint PRIMARY KEY,title text,category text,tags text,
                        description text,popularity float8,created_at timestamp);
                    CREATE TABLE events(id int PRIMARY KEY,user_id bigint,item_id bigint REFERENCES catalog,
                        action text,value float8,scene text,bucket text,position integer,exposure_id text,ts timestamp)
                    """);
            try (var connection = db.getConnection();
                 var input = Files.newInputStream(source.resolve("user_behavior.csv"))) {
                var copy = connection.unwrap(PGConnection.class).getCopyAPI();
                copy.copyIn("COPY catalog FROM STDIN WITH CSV HEADER", new java.io.ByteArrayInputStream(items));
                copy.copyIn("COPY events FROM STDIN WITH CSV HEADER", input);
            }
            assertEquals(digest, jdbc.queryForObject("""
                    SELECT encode(sha256(string_agg(sha256(convert_to(row_to_json(d)::text,'UTF8')),
                        ''::bytea ORDER BY id)),'hex') FROM
                    (SELECT id,user_id,item_id,action,value,scene,bucket,ts,position,exposure_id FROM events) d
                    """, String.class));
            jdbc.execute("""
                    CREATE VIEW training_v1.published_movie AS
                      SELECT '%1$s' AS dataset_id,item_id,category AS genres FROM catalog;
                    CREATE VIEW training_v1.published_rating AS
                      SELECT '%1$s' AS dataset_id,id AS row_no,user_id,item_id,value AS rating,
                        floor(extract(epoch FROM ts))::bigint AS event_seconds FROM events WHERE action='RATING'
                    """.formatted(dataset));
            var job = new DatasetFeaturesJob(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword(),
                    redis.getHost(), redis.getMappedPort(6379), "");
            String id = "--dataset-id=" + dataset;
            String end = "--cutoff-seconds=" + cutoff;
            var release = job.execute(new DefaultApplicationArguments("--scope=parallel", id, end, "--stage-only=true"));
            job.run(new DefaultApplicationArguments("--scope=parallel", id, end, "--verify-release=" + release.id()));
            var member = ReleaseAuditPlan.JSON.createObjectNode().put("release", release.id())
                    .put("manifest", read(redis, "GET", release.manifest()))
                    .put("expires", Long.parseLong(read(redis, "EXPIRETIME", release.manifest())));
            assertEquals("0", read(redis, "EXISTS", release.pointer()));
            assertEquals("OK", read(redis, "SAVE"));
            redis.copyFileFromContainer("/data/dump.rdb", output.resolve("dump.rdb").toString());
            Files.writeString(output.resolve("generation.json"), member.toString());
        }
    }

    private static String read(GenericContainer<?> server, String... args) throws Exception {
        var command = new java.util.ArrayList<>(List.of("redis-cli", "--raw"));
        command.addAll(List.of(args));
        var result = server.execInContainer(command.toArray(String[]::new));
        assertEquals(0, result.getExitCode());
        return result.getStdout().strip();
    }
}
