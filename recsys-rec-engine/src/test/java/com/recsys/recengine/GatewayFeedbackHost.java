package com.recsys.recengine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.common.dto.RecommendResponse;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** 在本轮 PostgreSQL 和 Redis 上启动独立行为服务，只把临时签名密钥共享给本轮网关。 */
final class GatewayFeedbackHost implements AutoCloseable {
    private final Path directory;
    private final Process service;
    private final String secret = UUID.randomUUID().toString();
    private final String port;

    GatewayFeedbackHost(Path directory, com.recsys.recengine.filter.seen.GatewayLiveProbe live) throws Exception {
        this.directory = directory;
        var pg = LocalGatewayServingIT.PG;
        var cache = LocalGatewayServingIT.CACHE;
        var log = directory.resolve("behavior.log");
        var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin/java").toString(),
                "-Duser.home=" + directory, "-Djava.net.preferIPv4Stack=true", "-XX:ActiveProcessorCount=2",
                "-Xmx512m", "-jar", System.getenv("PROBE_BEHAVIOR_JAR"), "--server.address=127.0.0.1",
                "--server.port=0", "--spring.cloud.nacos.config.enabled=false",
                "--spring.cloud.nacos.discovery.enabled=false", "--spring.cloud.nacos.config.import-check.enabled=false",
                "--spring.cloud.service-registry.auto-registration.enabled=false", "--management.tracing.enabled=false");
        var env = builder.environment();
        env.clear();
        env.putAll(Map.of("PG_HOST", pg.getHost(), "PG_PORT", pg.getMappedPort(5432).toString(),
                "PG_DB", pg.getDatabaseName(), "PG_USER", pg.getUsername(), "PG_PASSWORD", pg.getPassword(),
                "REDIS_HOST", cache.getHost(), "REDIS_PORT", cache.getMappedPort(6379).toString(),
                "NACOS_ADDR", "127.0.0.1:1", "KAFKA_SERVERS", "127.0.0.1:1", "RECSYS_INTERNAL_SECRET", secret));
        if (live != null) {
            env.put("KAFKA_SERVERS", live.bootstrap());
            builder.command().addAll(List.of("--recsys.behavior.events.capture-enabled=true",
                    "--recsys.behavior.events.relay-enabled=true", "--recsys.behavior.events.topic=" + live.liveTopic()));
        }
        if (Boolean.getBoolean("probe.delayed")) {
            builder.command().add("--recsys.behavior.recent-click-scope=local48");
        }
        service = builder.directory(directory.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            var started = Pattern.compile("Tomcat started on port (\\d+)");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            while (service.isAlive() && System.nanoTime() < deadline) {
                var match = started.matcher(Files.readString(log));
                if (match.find()) {
                    port = match.group(1);
                    return;
                }
                Thread.sleep(200);
            }
            throw new IllegalStateException("隔离行为服务启动失败");
        } catch (Exception failure) {
            close();
            throw failure;
        }
    }

    Map<String,String> settings() {
        return Map.of("BEHAVIOR_PORT", port, "RECSYS_SECURITY_ENABLED", "true", "RECSYS_INTERNAL_SECRET", secret,
                "RECSYS_EDGE_CASDOOR", "true", "CASDOOR_ISSUER", System.getenv("CASDOOR_ISSUER"),
                "CASDOOR_ORG", System.getenv("CASDOOR_ORG"), "CASDOOR_AUDIENCES", System.getenv("CASDOOR_AUDIENCES"),
                "CASDOOR_JWKS", System.getenv("CASDOOR_JWKS"));
    }

    interface ProjectionCheck { void confirm() throws Exception; }

    /** 浏览器驱动保留令牌，Java 只接收刷新后的公开推荐和耗时。 */
    RecommendResponse clickAndRefresh(int target, RecommendResponse previous, ObjectMapper json, ProjectionCheck projection) throws Exception {
        var result = directory.resolve("refresh.json");
        var builder = new ProcessBuilder("node", "../scripts/check_gateway_click.cjs");
        var env = builder.environment();
        env.clear();
        for (var name : List.of("HOME", "PATH", "PLAYWRIGHT_BROWSERS_PATH", "TMPDIR", "PROBE_LOGIN_FILE")) {
            if (System.getenv(name) != null) env.put(name, System.getenv(name));
        }
        env.put("GATEWAY_PORT", Integer.toString(target));
        var ready = directory.resolve("projection-ready");
        if (projection != null) env.put("PROBE_PROJECTION", ready.toString());
        var driver = builder.redirectOutput(result.toFile()).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try {
            var item = previous.items().getFirst();
            try (var stdin = driver.getOutputStream()) {
                json.writeValue(stdin, Map.of("userId", previous.userId(), "itemId", item.itemId(),
                        "exposureId", item.exposureId()));
            }
            if (projection != null) {
                // 浏览器告知首个点击已受理，Java 验证实际提交位点和副本后再放行刷新。
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(70);
                while (driver.isAlive() && !Files.exists(directory.resolve("click-accepted"))) {
                    if (System.nanoTime() >= until) throw new IllegalStateException("点击受理超时");
                    Thread.sleep(20);
                }
                if (!driver.isAlive()) throw new IllegalStateException("登录点击进程提前结束");
                projection.confirm();
                Files.createFile(ready);
            }
            if (!driver.waitFor(75, TimeUnit.SECONDS) || driver.exitValue() != 0)
                throw new IllegalStateException("统一认证点击验证失败");
            var data = json.readTree(result.toFile());
            System.out.printf("GATEWAY_CLICK clickMs=%d refreshMs=%d%n",
                    data.required("clickMs").asInt(), data.required("refreshMs").asInt());
            if (projection != null) System.out.printf("GATEWAY_LIVE offset=1 projectionWaitMs=%d%n",
                    data.required("projectionMs").asInt());
            return json.treeToValue(data.required("page"), RecommendResponse.class);
        } finally {
            if (driver.isAlive()) driver.destroyForcibly().waitFor();
        }
    }

    @Override public void close() throws InterruptedException {
        service.destroy();
        if (!service.waitFor(10, TimeUnit.SECONDS)) service.destroyForcibly().waitFor();
    }
}
