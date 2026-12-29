package com.recsys.console.observation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.platform.web.PublicHttpException;
import java.io.InputStream;
import java.io.ByteArrayOutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.util.concurrent.*;
import static com.recsys.console.observation.ObservationGuard.*;

/** 固定来源、禁止重定向和重试，独立并发预算包含读取与解析。 */
final class BoundedSource {
    private final Semaphore permits = new Semaphore(4);
    private final URI base;
    private final ObjectMapper json;

    BoundedSource(String address, ObjectMapper json) {
        this.json = json;
        this.base = URI.create(address.replaceAll("/+$", ""));
        if (base.getHost() == null || base.getUserInfo() != null || base.getQuery() != null
                || base.getFragment() != null || !base.getScheme().matches("https?")) {
            throw new IllegalArgumentException("无效的观测源");
        }
    }

    /** 慢请求即使未能立刻取消，也持有许可直至读取退出，避免形成无界积压。 */
    JsonNode fetch(String path, boolean missingIsHidden) {
        verify(permits.tryAcquire());
        var task = new FutureTask<>(() -> load(path, missingIsHidden));
        var thread = Thread.ofVirtual().name("observation-source").start(() -> {
            try { task.run(); }
            finally { permits.release(); }
        });
        try {
            return task.get(2, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof PublicHttpException publicError) throw publicError;
            throw unavailable();
        } catch (TimeoutException e) {
            throw unavailable();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } finally {
            if (!task.isDone()) thread.interrupt();
        }
    }

    private JsonNode load(String path, boolean missingIsHidden) throws Exception {
        var url = URI.create(base.toString() + path).toURL();
        var conn = (HttpURLConnection) url.openConnection();
        conn.setInstanceFollowRedirects(false);
        conn.setConnectTimeout(300);
        conn.setReadTimeout(1600);
        conn.setUseCaches(false);
        conn.setRequestProperty("Accept", "application/json");
        try {
            int status = conn.getResponseCode();
            if (missingIsHidden) visible(status != 404);
            int limit = 2 * 1024 * 1024;
            verify(status == 200 && conn.getContentLengthLong() <= limit);
            try (InputStream input = conn.getInputStream()) {
                var data = new ByteArrayOutputStream();
                byte[] chunk = new byte[8192];
                for (int count; (count = input.read(chunk)) >= 0;) {
                    verify(data.size() + count <= limit && !Thread.currentThread().isInterrupted());
                    data.write(chunk,0,count);
                }
                JsonNode result = json.readTree(data.toByteArray());
                verify(result != null && result.isObject());
                return result;
            }
        } finally {
            conn.disconnect();
        }
    }
}
