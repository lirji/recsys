package com.recsys.recengine.feed;

import com.recsys.ad.AdDeadline;
import com.recsys.ad.AdLane;
import com.recsys.ad.AdProperties;
import io.grpc.Context;

import java.util.concurrent.*;
import java.util.function.Supplier;

/** 仅调度尚未冻结的纯广告候选。自然调用留在请求线程，拒绝后禁止同步补投。 */
public final class FeedCandidateCoordinator implements AutoCloseable {
    private final AdProperties.FeedCandidates policy;
    private final AdLane lane;

    /** 默认不开池。纯候选与旧投放、下游召回分别占槽，禁止排队。 */
    public FeedCandidateCoordinator(AdProperties properties) {
        policy = properties.getFeedCandidates();
        if (!policy.isEnabled()) {
            lane = null;
            return;
        }
        if (policy.getWorkers() < 1 || policy.getWorkers() > 4 || policy.getPending() != 0
                || policy.getQueueMs() <= 0 || policy.getBudgetMs() > 10000) {
            throw new IllegalArgumentException("纯候选池或时限超出隔离配置范围");
        }
        AdDeadline.start(policy, Long.MAX_VALUE);
        lane = new AdLane("feed-pure-candidates", policy.getWorkers(), 0);
    }

    /** 请求入口先扣除调用方约束；恢复、读库、解析均消耗同一份预算。 */
    AdDeadline start() {
        if (lane == null) return null;
        var context = Context.current();
        var parent = context.getDeadline();
        long left = parent == null ? Long.MAX_VALUE : parent.timeRemaining(TimeUnit.NANOSECONDS);
        var current = AdDeadline.current();
        if (current != null) left = Math.min(left, current.remainingNanos());
        return AdDeadline.start(policy, context.isCancelled() ? 0 : left);
    }

    /** 失败也返回已结束的句柄，保证自然路径继续，且不会退回无时限调用。 */
    <T> CompletableFuture<T> submit(long user, AdDeadline deadline, Supplier<T> action) {
        try {
            deadline.check();
            long queued = System.nanoTime();
            long queueCap = TimeUnit.MILLISECONDS.toNanos(policy.getQueueMs());
            return lane.submit(user, () -> deadline.call(() -> {
                if (System.nanoTime() - queued >= queueCap) {
                    throw new CompletionException(new TimeoutException("纯候选启动超时"));
                }
                return action.get();
            }));
        } catch (RejectedExecutionException | CompletionException ex) {
            return CompletableFuture.failedFuture(ex);
        }
    }

    /** 只取消等待，实际执行槽由 AdLane 在底层调用退出时释放。合并前再次检查迟到结果。 */
    <T> T await(CompletableFuture<T> pending, AdDeadline deadline) {
        try {
            deadline.check();
            T value = pending.get(deadline.remainingNanos(), TimeUnit.NANOSECONDS);
            deadline.check();
            return value;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new CompletionException(ex);
        } catch (ExecutionException ex) {
            throw new CompletionException(ex.getCause());
        } catch (TimeoutException ex) {
            throw new CompletionException(ex);
        } finally {
            pending.cancel(false);
        }
    }

    /** 低基数原因用于区分容量拒绝、超时、取消与下游异常，不暴露业务数据。 */
    static String failure(RuntimeException error) {
        Throwable cause = error;
        while (cause instanceof CompletionException && cause.getCause() != null) cause = cause.getCause();
        if (cause instanceof TimeoutException) return "timeout";
        if (cause instanceof RejectedExecutionException) return "rejected";
        if (cause instanceof InterruptedException || cause instanceof CancellationException) return "cancelled";
        return "unavailable";
    }

    /** 停机拒绝新任务，已接受的工作自然排空。 */
    @Override public void close() {
        if (lane != null) lane.close();
    }
}
