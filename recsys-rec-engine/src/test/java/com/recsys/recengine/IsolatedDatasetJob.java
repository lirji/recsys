package com.recsys.recengine;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

/** 离线进程只接收本轮测试容器的连接信息，禁止沿用宿主数据库配置。 */
public final class IsolatedDatasetJob {
    private IsolatedDatasetJob() {}

    /** 运行带时限的离线步骤，退出前回收子进程。 */
    public static void run(PostgreSQLContainer<?> pg, GenericContainer<?> cache, Path directory, String name, String... extra) throws Exception {
        var args = new java.util.ArrayList<>(List.of(Path.of(System.getProperty("java.home"),"bin/java").toString(),
                "-Xmx1200m", "-XX:ActiveProcessorCount=3", "-jar", System.getenv("BATCH2_OFFLINE_JAR"),
                "--job=" + name, "--dataset-id=" + System.getenv("PROBE_DATA_ID"),
                "--cutoff-seconds=" + System.getenv("PROBE_CUTOFF")));
        args.addAll(List.of(extra));
        var pb = new ProcessBuilder(args).redirectErrorStream(true).redirectOutput(directory.resolve(name+".log").toFile());
        var env = pb.environment();
        env.clear();
        env.put("DATASET_JDBC_URL", pg.getJdbcUrl());
        env.put("DATASET_DB_USER", pg.getUsername());
        env.put("DATASET_DB_PASSWORD", pg.getPassword());
        env.put("DATASET_REDIS_HOST", cache.getHost());
        env.put("DATASET_REDIS_PORT", cache.getMappedPort(6379).toString());
        var child = pb.start();
        try {
            assertTrue(child.waitFor(300, TimeUnit.SECONDS), name);
            assertEquals(0, child.exitValue(), name);
        } finally {
            if (child.isAlive()) child.destroyForcibly().waitFor();
        }
    }
}
