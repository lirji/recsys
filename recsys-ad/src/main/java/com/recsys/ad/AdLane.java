package com.recsys.ad;

import org.slf4j.MDC;

import java.util.concurrent.*;
import java.util.function.Supplier;
import java.util.concurrent.atomic.AtomicReference;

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
        var task = new Task<T>(user, work);
        if (user > 0 && !active.add(user)) throw new RejectedExecutionException();
        try {
            pool.execute(task);
            return task.result;
        } catch (RuntimeException | Error failure) {
            task.discard();
            throw failure;
        }
    }

    private enum Stage { QUEUED, RUNNING, EXITED }

    /** 队列和在途共享唯一释放权。取消等待不打断已经开始的调用，避免误判旧投放结果。 */
    private final class Task<T> implements Runnable {
        final AtomicReference<Stage> stage = new AtomicReference<>(Stage.QUEUED);
        final long user;
        final Supplier<T> work;
        final java.util.Map<String,String> context = MDC.getCopyOfContextMap();
        final CompletableFuture<T> result = new CompletableFuture<>();

        Task(long user, Supplier<T> work) {
            this.user = user;
            this.work = java.util.Objects.requireNonNull(work);
            result.whenComplete((value, failure) -> {
                if (result.isCancelled()) discard();
            });
        }

        void discard() {
            if (!stage.compareAndSet(Stage.QUEUED, Stage.EXITED)) return;
            pool.remove(this);
            if (user > 0) active.remove(user);
        }

        @Override public void run() {
            if (!stage.compareAndSet(Stage.QUEUED, Stage.RUNNING)) return;
            try {
                T value;
                try {
                    var previous = MDC.getCopyOfContextMap();
                    try {
                        if (context == null) MDC.clear(); else MDC.setContextMap(context);
                        value = work.get();
                    } finally {
                        if (previous == null) MDC.clear(); else MDC.setContextMap(previous);
                    }
                } finally {
                    stage.set(Stage.EXITED);
                    if (user > 0) active.remove(user);
                }
                result.complete(value);
            } catch (Throwable failure) {
                result.completeExceptionally(failure);
            }
        }
    }

    /** 停机协调先拒新，等底层退出后才关闭只读池。 */
    boolean awaitExit(long nanos) throws InterruptedException {return pool.awaitTermination(nanos,TimeUnit.NANOSECONDS);}
    int queued() {return pool.getQueue().size();}
    int running() {return pool.getActiveCount();}

    /** 已接收的旧投放可能涉及扣费，关停时允许自然收尾。 */
    @Override public void close() { pool.shutdown(); }
}
