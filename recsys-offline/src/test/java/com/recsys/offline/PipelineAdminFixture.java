package com.recsys.offline;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.MountableFile;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** 独占调度中心与注册库。只读本机指定的官方发行物，禁止继承外部数据库、令牌与调度地址。 */
final class PipelineAdminFixture implements AutoCloseable {
    private final GenericContainer<?> mysql = new GenericContainer<>("mysql:8.4")
            .withExposedPorts(3306)
            .withEnv("MYSQL_ROOT_PASSWORD", UUID.randomUUID().toString())
            .waitingFor(Wait.forLogMessage(".*ready for connections.*port: 3306.*\\n", 1));
    private final List<Process> processes = new ArrayList<>();
    private final String token = UUID.randomUUID().toString();
    private final Path root;
    private final int adminPort;

    PipelineAdminFixture(Path root) throws Exception {
        this.root = root;
        adminPort = freePort();
    }

    private int freePort() throws Exception {
        try (var socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            return socket.getLocalPort();
        }
    }

    void start(Path dist) throws Exception {
        var jar = dist.resolve("xxl-job-admin/target/xxl-job-admin-3.4.2.jar");
        assertTrue(Files.isRegularFile(jar));
        mysql.withCopyFileToContainer(MountableFile.forHostPath(dist.resolve("doc/db/tables_xxl_job.sql")),
                "/docker-entrypoint-initdb.d/schema.sql").start();
        var admin = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-XX:ActiveProcessorCount=2", "-Xmx512m", "-jar", jar.toString());
        var env = admin.environment();
        env.clear();
        env.put("SERVER_ADDRESS", "127.0.0.1");
        env.put("SERVER_PORT", Integer.toString(adminPort));
        env.put("LOG_HOME", root.toString());
        env.put("SPRING_DATASOURCE_URL", "jdbc:mysql://" + mysql.getHost() + ":" + mysql.getMappedPort(3306)
                + "/xxl_job?allowPublicKeyRetrieval=true&useSSL=false&serverTimezone=UTC");
        env.put("SPRING_DATASOURCE_PASSWORD", mysql.getEnvMap().get("MYSQL_ROOT_PASSWORD"));
        env.put("XXL_JOB_ACCESSTOKEN", token);
        launch(admin, "admin");
        await("SELECT COUNT(*) FROM xxl_job_lock", "1", 30);
        long end = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (true) {
            try (var socket = new java.net.Socket("127.0.0.1", adminPort)) {
                return;
            } catch (java.net.ConnectException notReady) {
                assertTrue(processes.getFirst().isAlive() && System.nanoTime() < end, "调度中心启动失败");
                Thread.sleep(300);
            }
        }
    }

    private void launch(ProcessBuilder builder, String name) throws Exception {
        processes.add(builder.directory(root.toFile()).redirectErrorStream(true)
                .redirectOutput(root.resolve(name + ".log").toFile()).start());
    }

    /** 每个执行器使用单独的注册名和日志目录，避免同进程静态状态或回调重试文件互相干扰。 */
    void worker(ProcessBuilder worker, String pin, int id) throws Exception {
        String name = "pipeline-" + id;
        int port = freePort();
        var env = worker.environment();
        env.put("JOBS_PIPELINE_SHA256", pin);
        env.put("XXL_JOB_ADMIN", "http://127.0.0.1:" + adminPort);
        env.put("XXL_JOB_ACCESS_TOKEN", token);
        env.put("XXL_JOB_APP", name);
        env.put("XXL_JOB_IP", "127.0.0.1");
        env.put("XXL_JOB_PORT", Integer.toString(port));
        env.put("XXL_JOB_LOG_DIR", root.resolve(name).toString());
        launch(worker, name);
        String address = "http://127.0.0.1:" + port + "/";
        await("SELECT COUNT(*) FROM xxl_job_registry WHERE registry_key='" + name
                + "' AND registry_value='" + address + "'", "1", 50);
        sql("INSERT INTO xxl_job_group(id,app_name,title,address_type,address_list,update_time) VALUES ("
                + id + ",'" + name + "','pipeline',1,'" + address + "',NOW())");
    }

    /** 两个独立调度任务在同一秒触发，关闭框架自动重试以观察业务层真实竞争。 */
    void schedule(String pin) throws Exception {
        assertTrue(pin.matches("[0-9a-f]{64}"));
        sql("""
                INSERT INTO xxl_job_info(job_group,job_desc,add_time,update_time,author,schedule_type,schedule_conf,
                    executor_route_strategy,executor_handler,executor_param,executor_block_strategy,
                    glue_type,glue_updatetime,trigger_status,trigger_next_time)
                SELECT id,'pipeline',NOW(),NOW(),'test','FIX_RATE','3600','FIRST','recsysDatasetPipeline',
                    '%s','SERIAL_EXECUTION','BEAN',NOW(),1,UNIX_TIMESTAMP()*1000+7000
                FROM xxl_job_group WHERE id IN (81,82)
                """.formatted(pin));
    }

    String sql(String statement) throws Exception {
        var result = mysql.execInContainer("sh", "-c",
                "MYSQL_PWD=\"$MYSQL_ROOT_PASSWORD\" mysql -N -B xxl_job -e \"$1\"", "mysql", statement);
        assertEquals(0, result.getExitCode(), result.getStderr());
        return result.getStdout().strip();
    }

    void await(String statement, String expected, int seconds) throws Exception {
        long end = System.nanoTime() + Duration.ofSeconds(seconds).toNanos();
        while (true) {
            for (var process : processes) assertTrue(process.isAlive(), "调度进程提前退出");
            String actual = sql(statement);
            if (expected.equals(actual)) return;
            if (System.nanoTime() >= end) {
                fail("等待调度超时，最近状态 " + actual + "，调度及回调码 "
                        + sql("SELECT job_id,trigger_code,handle_code FROM xxl_job_log"));
            }
            Thread.sleep(500);
        }
    }

    @Override public void close() throws Exception {
        try {
            for (var process : processes.reversed()) {
                process.destroy();
                if (!process.waitFor(10, TimeUnit.SECONDS)) process.destroyForcibly();
            }
        } finally {
            mysql.stop();
        }
    }
}
