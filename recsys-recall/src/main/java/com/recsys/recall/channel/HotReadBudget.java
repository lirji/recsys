package com.recsys.recall.channel;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.recall.RecallItem;
import com.recsys.recall.RecallProperties;
import com.recsys.recall.execution.RecallExecution;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Supplier;

/** 热门Redis故障与单飞回源；共享Future超时不取消实际DB调用，否则会重新放大回源。 */
final class HotReadBudget implements AutoCloseable {
    private final ThreadPoolExecutor redisPool;
    private final ThreadPoolExecutor databasePool;
    private final RecallProperties.CacheBudget config;
    private final MeterRegistry meters;
    private final AtomicLong blockedUntil = new AtomicLong();
    private final Object lock = new Object();
    private volatile RecallExecution.Task<List<RecallItem>> pending;
    private volatile Snapshot snapshot;
    // 受 lock 保护。一次快照只能触发一次提前刷新，失败也不在到期前反复穿透。
    private Snapshot attempted;
    private final ScheduledThreadPoolExecutor timer;
    private ScheduledFuture<?> alarm;
    private Snapshot armed;
    // 只在 lock 内更新。首次穿透仅给一次提前量，持续命中时最多允许三次唤醒，绝不累加。
    private int refreshCredits;
    private final int activeCredits;
    private volatile boolean closed;
    private final AtomicReference<Batch> batch=new AtomicReference<>();
    private record Batch(int limit,CompletableFuture<List<RecallItem>> done) {}
    private record Snapshot(int limit, long validUntil, List<RecallItem> items) { }

    HotReadBudget(RecallProperties.CacheBudget config, MeterRegistry meters) {
        if (config.getRedisWaitMs() < 1 || config.getRedisWaitMs() > 1000 || config.getDatabaseWaitMs() < 1
                || config.getDatabaseWaitMs() > 1000 || config.getFailureCooldownMs() < 1 || config.getFailureCooldownMs() > 60_000
                || config.getSnapshotTtlMs() < 1 || config.getSnapshotTtlMs() > 1000
                || config.getRefreshAheadMs() < 0 || config.getRefreshAheadMs() >= config.getSnapshotTtlMs())
            throw new IllegalArgumentException(ErrorCode.VALIDATION_FAILED.displayMessage());
        if (config.isTimedRefresh() && (!config.isShareHot() || config.getRefreshAheadMs() == 0))
            throw new IllegalArgumentException(ErrorCode.VALIDATION_FAILED.displayMessage());
        // 按一份 TTL 内的刷新周期数给活跃读分配额度。临近唤醒的命中可能立即消耗一次。
        long interval = config.getSnapshotTtlMs() - config.getRefreshAheadMs();
        activeCredits = (int) Math.min(3L, Math.ceilDiv(config.getSnapshotTtlMs(), interval));
        timer = config.isTimedRefresh() ? new ScheduledThreadPoolExecutor(1,
                Thread.ofPlatform().daemon().inheritInheritableThreadLocals(false).name("hot-refresh").factory()) : null;
        if (timer != null) timer.setRemoveOnCancelPolicy(true);
        this.config = config; this.meters = meters;
        redisPool = RecallExecution.pool("hot-redis", config.getRedisThreads(), 0, meters);
        // pending 限制最多一份真实回源。预留一个交接位置，避免前一任务刚释放锁、工作线程尚未回到取件时误拒绝。
        databasePool = RecallExecution.pool("hot-database", 1, 1, meters);
    }

    List<RecallItem> read(int limit, Supplier<List<RecallItem>> redis, Supplier<List<RecallItem>> database) {
        return read(limit,redis,database,Long.MAX_VALUE);
    }

    /** 仅限已通过准入的调用方。协调线程不访问外部资源，等待者不延长首读时限，也不能取消其他请求。 */
    List<RecallItem> shared(int limit,Supplier<List<RecallItem>> redis,Supplier<List<RecallItem>> database,long deadline)
            throws InterruptedException,TimeoutException,ExecutionException {
        if(Thread.currentThread().isInterrupted()) throw new InterruptedException();
        if(System.nanoTime()>=deadline) throw new TimeoutException();
        if(closed) throw new CancellationException();
        var created=new Batch(limit,new CompletableFuture<>());
        var running=batch.compareAndExchange(null,created);
        if(running!=null) {
            if(limit!=running.limit) throw new RejectedExecutionException();
            count("shared_wait");
            try {
                return running.done.get(Math.max(0,deadline-System.nanoTime()),TimeUnit.NANOSECONDS);
            } catch(ExecutionException failure) {
                if(failure.getCause() instanceof TimeoutException timeout) throw timeout;
                throw failure;
            }
        }
        try {
            var rows=List.copyOf(read(limit,redis,database,deadline));
            if(Thread.currentThread().isInterrupted()) throw new InterruptedException();
            if(System.nanoTime()>=deadline) throw new TimeoutException();
            if(closed) throw new CancellationException();
            created.done.complete(rows);
            return rows;
        } catch(CompletionException failure) {
            // 数据库等待耗尽与查询执行出错要分开计数，跟随者沿用同一次回源的失败。
            Throwable cause=failure.getCause();
            if(cause instanceof ExecutionException task) cause=task.getCause();
            if(cause instanceof TimeoutException timeout) {
                created.done.completeExceptionally(timeout);
                throw timeout;
            }
            created.done.completeExceptionally(failure);
            throw failure;
        } finally {
            if(!created.done.isDone()) created.done.completeExceptionally(new CancellationException());
            batch.compareAndSet(created,null);
        }
    }

    private static long remaining(long deadline,long millis) {
        long cap=TimeUnit.MILLISECONDS.toNanos(millis);
        return deadline==Long.MAX_VALUE ? cap : Math.max(0,Math.min(cap,deadline-System.nanoTime()));
    }

    private List<RecallItem> read(int limit,Supplier<List<RecallItem>> redis,Supplier<List<RecallItem>> database,long deadline) {
        if (closed || Thread.currentThread().isInterrupted()) return List.of();
        if (limit < 1 || limit > 1000) throw new IllegalArgumentException(ErrorCode.VALIDATION_FAILED.displayMessage());
        if (System.nanoTime() >= blockedUntil.get()) {
            var task = new RecallExecution.Task<>(redisPool, Math.min(deadline,System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(config.getRedisWaitMs())), redis::get, () -> { });
            try {
                redisPool.execute(task);
                var result = task.get(remaining(deadline,config.getRedisWaitMs()), TimeUnit.NANOSECONDS);
                if (!result.isEmpty()) {
                    if (timer != null) synchronized (lock) { refreshCredits = 0; }
                    return result;
                }
            } catch (InterruptedException interrupted) {
                task.cancel(true); Thread.currentThread().interrupt(); count("interrupted"); return List.of();
            } catch (ExecutionException | TimeoutException | RejectedExecutionException failure) {
                task.cancel(true); blockedUntil.set(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(config.getFailureCooldownMs()));
                count("redis_unavailable");
                // 保留既有总数，另记本地执行器观察到的失败阶段，不推断 Redis 服务端根因。
                String reason = switch (failure) {
                    case RejectedExecutionException ignored -> "rejected";
                    case TimeoutException ignored -> "wait_timeout";
                    case ExecutionException error -> error.getCause() instanceof TimeoutException
                            ? "task_timeout" : "execution_error";
                    default -> "execution_error";
                };
                meters.counter("recsys.recall.hot.failure", "reason", reason, "source", "redis").increment();
            }
        }
        if(System.nanoTime()>=deadline) return List.of();
        Snapshot cached = snapshot;
        long lead = deadline != Long.MAX_VALUE && config.isShareHot()
                ? TimeUnit.MILLISECONDS.toNanos(config.getRefreshAheadMs()) : 0;
        if (timer == null && cached != null && cached.limit == limit && cached.validUntil - System.nanoTime() > lead) {
            count("snapshot_hit");
            return cached.items;
        }
        RecallExecution.Task<List<RecallItem>> current;
        synchronized (lock) {
            if (closed || Thread.currentThread().isInterrupted()) return List.of();
            cached = snapshot;
            long remaining = cached != null && cached.limit == limit ? cached.validUntil - System.nanoTime() : 0;
            boolean hit = remaining > 0;
            current = pending;
            if (timer != null && lead > 0) {
                // 到达召回的间隔还包含前序处理。按周期重置额度，不延长任一快照。
                refreshCredits = hit ? activeCredits : 1;
                if (remaining > lead) arm(cached, database);
            }
            if (hit) {
                count("snapshot_hit");
                if (remaining > lead || attempted == cached || current != null) return cached.items;
                // 仍可用时只提交刷新，不等待慢库。过期后按原预算等待同一个任务。
                attempted = cached;
                count("refresh_ahead");
            }
            if (current == null || current.isDone() && !current.isCancelled()) {
                try { current = submitLoad(limit, database, deadline, lead > 0); }
                catch (RejectedExecutionException rejected) {
                    count("database_rejected");
                    meters.counter("recsys.recall.hot.failure","source","database","reason","rejected").increment();
                    if (hit && System.nanoTime() < cached.validUntil) return cached.items;
                    if(deadline!=Long.MAX_VALUE) throw rejected;
                    return List.of();
                }
            } else count("database_coalesced");
            if (hit && System.nanoTime() < cached.validUntil) return cached.items;
        }
        try { return current.get(remaining(deadline,config.getDatabaseWaitMs()), TimeUnit.NANOSECONDS); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); count("interrupted"); return List.of(); }
        catch (ExecutionException | TimeoutException | CancellationException failure) {
            count("database_unavailable");
            String reason = switch (failure) {
                case TimeoutException ignored -> "wait_timeout";
                case CancellationException ignored -> "cancelled";
                case ExecutionException error -> error.getCause() instanceof TimeoutException
                        ? "task_timeout" : "execution_error";
                default -> "execution_error";
            };
            meters.counter("recsys.recall.hot.failure","source","database","reason",reason).increment();
            // 并发读有独立结果状态，依赖失败不能记为一次成功的空目录。
            if(deadline!=Long.MAX_VALUE) throw new CompletionException(failure);
            return List.of();
        }
    }

    /** 调用方持锁。定时器只提交任务，真正的读仍独占原有的单飞槽和数据库执行器。 */
    private RecallExecution.Task<List<RecallItem>> submitLoad(int limit, Supplier<List<RecallItem>> database,
                                                            long deadline, boolean requested) {
        var reference = new AtomicReference<RecallExecution.Task<List<RecallItem>>>();
        var task = new RecallExecution.Task<List<RecallItem>>(databasePool,
                Math.min(deadline, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(config.getDatabaseWaitMs())), () -> {
            count("database_load");
            List<RecallItem> rows;
            try { rows = List.copyOf(database.get()); }
            catch (RuntimeException error) {
                if (!requested && timer != null) count("refresh_failed");
                throw error;
            }
            // 空目录不能阻挡后续复灌。后台查询只能消耗现有额度，不能给自己补充额度。
            var loaded = rows.isEmpty() ? null : new Snapshot(limit,
                    System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(config.getSnapshotTtlMs()), rows);
            snapshot = loaded;
            if (timer != null && loaded != null) arm(loaded, database);
            return rows;
        }, () -> { synchronized (lock) { if (pending == reference.get()) pending = null; } });
        reference.set(task);
        pending = task;
        try { databasePool.execute(task); }
        catch (RejectedExecutionException rejected) { task.cancel(false); throw rejected; }
        return task;
    }

    /** 仅保留当前代的一次唤醒。与请求触发共用 attempted，迟到或已换代时不再回源。 */
    private void arm(Snapshot target, Supplier<List<RecallItem>> database) {
        synchronized (lock) {
            if (closed || refreshCredits == 0 || target != snapshot || armed == target || attempted == target) return;
            if (alarm != null) alarm.cancel(false);
            armed = target;
            long delay = target.validUntil - System.nanoTime() - TimeUnit.MILLISECONDS.toNanos(config.getRefreshAheadMs());
            alarm = timer.schedule(() -> {
                synchronized (lock) {
                    if (armed == target) armed = null;
                    if (closed || refreshCredits == 0 || snapshot != target || attempted == target || pending != null
                            || System.nanoTime() >= target.validUntil) return;
                    refreshCredits--;
                    attempted = target;
                    count("timed_refresh");
                    try { submitLoad(target.limit, database, target.validUntil, false); }
                    catch (RejectedExecutionException rejected) { count("database_rejected"); }
                }
            }, delay, TimeUnit.NANOSECONDS);
        }
    }

    private void count(String outcome) { meters.counter("recsys.recall.hot", "outcome", outcome).increment(); }
    @Override public void close() {
        synchronized (lock) {
            closed = true;
            if (timer != null) timer.shutdownNow();
        }
        var active=batch.get();
        if(active!=null) active.done.cancel(false);
        RecallExecution.stop(redisPool);
        RecallExecution.stop(databasePool);
    }
}
