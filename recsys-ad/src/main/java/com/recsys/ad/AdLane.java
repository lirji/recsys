package com.recsys.ad;

import org.slf4j.MDC;

import java.util.concurrent.*;
import java.util.function.Supplier;

/** 独立的广告执行通道。每个用户最多在途一次，实际调用退出后才释放名额。 */
public final class AdLane implements AutoCloseable {
    private final java.util.Set<Long> active = ConcurrentHashMap.newKeySet();
    private final ThreadPoolExecutor pool;

    /** 旧混排禁止排队，纯召回允许短队列。 */
    public AdLane(String name, int workers, int pending) {
        pool = new ThreadPoolExecutor(workers, workers, 0, TimeUnit.MILLISECONDS,
                pending == 0 ? new SynchronousQueue<>() : new ArrayBlockingQueue<>(pending), task -> {
                    Thread thread = new Thread(task, name);
                    thread.setDaemon(true);
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
    }

    /** 拒绝发生在提交阶段，调用方可安全降级。匿名请求仅受全局容量限制。 */
    public <T> CompletableFuture<T> submit(long user, Supplier<T> work) {
        var context = MDC.getCopyOfContextMap();
        if (user > 0 && !active.add(user)) throw new RejectedExecutionException();
        try {
            return CompletableFuture.supplyAsync(() -> {
                var previous = MDC.getCopyOfContextMap();
                try {
                    if (context == null) MDC.clear(); else MDC.setContextMap(context);
                    return work.get();
                } finally {
                    if (user > 0) active.remove(user);
                    if (previous == null) MDC.clear(); else MDC.setContextMap(previous);
                }
            }, pool);
        } catch (RuntimeException failure) {
            if (user > 0) active.remove(user);
            throw failure;
        }
    }

    /** 已接收的旧投放可能涉及扣费，关停时允许自然收尾。 */
    @Override public void close() { pool.shutdown(); }
}
