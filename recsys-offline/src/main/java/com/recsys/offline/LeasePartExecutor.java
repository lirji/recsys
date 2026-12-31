package com.recsys.offline;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import io.opentelemetry.context.Context;
import org.slf4j.MDC;

import java.time.Duration;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 每次领取独占一个计算线程，调度线程只在等待当前片时续租。
 * 租约操作和保存检查点均留在调度线程，计算线程即使忽略中断也没有提交路径。
 */
final class LeasePartExecutor implements AutoCloseable {
    private final ThreadPoolExecutor worker;
    private final long renewNanos;
    private final long timeoutNanos;
    private final Runnable renew;

    LeasePartExecutor(int leaseSeconds, Duration timeout, Runnable renew) {
        this.renewNanos = TimeUnit.SECONDS.toNanos(leaseSeconds) / 3;
        this.timeoutNanos = timeout.toNanos();
        this.renew = renew;
        var factory = Thread.ofPlatform().name("offline-lease-part-", 1)
                .daemon(true).inheritInheritableThreadLocals(false).factory();
        worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(1), factory, new ThreadPoolExecutor.AbortPolicy());
    }

    /** 仅显式传递追踪上下文，禁止跨线程复用 Spring 事务资源。 */
    <T> T execute(Callable<T> task) throws Exception {
        var context = Context.current();
        var trace = MDC.getCopyOfContextMap();
        long started = System.nanoTime();
        var future = worker.submit(() -> {
            try (var ignored = context.makeCurrent()) {
                if (trace != null) MDC.setContextMap(trace);
                T value = task.call();
                if (Thread.currentThread().isInterrupted()) throw new PublicErrorException(ErrorCode.JOB_INTERRUPTED);
                return value;
            } finally {
                MDC.clear();
            }
        });
        try {
            while (true) {
                try {
                    var result = future.get(Math.min(renewNanos, remaining(started)), TimeUnit.NANOSECONDS);
                    remaining(started);
                    return result;
                } catch (TimeoutException waiting) {
                    // 先判断硬截止，不能因定期续租而永久占用卡死的片。
                    remaining(started);
                    renew.run();
                } catch (ExecutionException failure) {
                    if (failure.getCause() instanceof Exception cause) throw cause;
                    if (failure.getCause() instanceof Error error) throw error;
                    throw failure;
                }
            }
        } finally {
            future.cancel(true);
        }
    }

    private long remaining(long started) {
        long left = timeoutNanos - (System.nanoTime() - started);
        if (left <= 0) throw new PublicErrorException(ErrorCode.JOB_INTERRUPTED);
        return left;
    }

    /** 原生推理可能无法立即停止，限定退出等待，绝不为滞留线程继续续租。 */
    @Override public void close() {
        worker.shutdownNow();
        try {
            if (!worker.awaitTermination(1, TimeUnit.SECONDS)) {
                org.slf4j.LoggerFactory.getLogger(LeasePartExecutor.class).warn("分片线程未及时响应中断，已停止续租");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
