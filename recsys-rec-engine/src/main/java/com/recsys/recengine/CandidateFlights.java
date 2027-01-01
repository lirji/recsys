package com.recsys.recengine;

import com.recsys.platform.web.PersonalRequests;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** 仅合并同一冻结代的候选计算。每个请求独立核对已看、生成交付号并记自己的曝光。 */
final class CandidateFlights {
    private final ConcurrentMap<RecCache.Scope,Task> running=new ConcurrentHashMap<>();
    private final Semaphore capacity;
    private final ConcurrentMap<Long,Integer> users=new ConcurrentHashMap<>();
    private final int perUser;
    private final int followers;

    CandidateFlights(int scopes,int followers) {
        this.capacity=new Semaphore(scopes);
        // 为冷用户至少预留一半并行范围。单槽测试仍允许一位首请求。
        this.perUser=Math.max(1,scopes/2);
        this.followers=followers;
    }

    private static final class Task {
        final CompletableFuture<RecCache.CacheEntry> done=new CompletableFuture<>();
        final AtomicInteger waiting=new AtomicInteger();
    }

    /** 在固定范围数和跟随者上限内加入，满载不额外发起回源。 */
    Ticket enter(RecCache.Scope scope) {
        var created=new Task();
        var task=running.computeIfAbsent(scope,k->{
            if(!capacity.tryAcquire()) throw PersonalRequests.unavailable();
            try {
                users.compute(k.userId(), (id,count)->{
                    if(count==null) return 1;
                    if(count>=perUser) throw PersonalRequests.unavailable();
                    return count+1;
                });
                return created;
            } catch(RuntimeException failure) {
                capacity.release();
                throw failure;
            }
        });
        if(created!=task && task.waiting.incrementAndGet()>followers) {
            task.waiting.decrementAndGet();
            throw PersonalRequests.unavailable();
        }
        return new Ticket(scope,task,created==task);
    }

    final class Ticket implements AutoCloseable {
        private final RecCache.Scope scope;
        private final Task task;
        private final boolean leader;
        private boolean closed;

        private Ticket(RecCache.Scope scope,Task task,boolean leader) {
            this.scope=scope;this.task=task;this.leader=leader;
        }
        boolean leader() { return leader; }

        /** 等待超时仅影响本次请求，不能取消其他正在等待的请求或原始计算。 */
        RecCache.CacheEntry await(int timeoutMs) {
            if(leader || closed) throw new IllegalStateException("当前请求不可等待");
            try { return task.done.get(timeoutMs,TimeUnit.MILLISECONDS); }
            catch(InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw PersonalRequests.unavailable();
            } catch(ExecutionException|TimeoutException failed) { throw PersonalRequests.unavailable(); }
        }

        void complete(RecCache.CacheEntry value) {
            if(!leader || closed || value.items().stream().anyMatch(i->i.exposureId()!=null)) {
                throw new IllegalStateException("只能分享未签发候选");
            }
            task.done.complete(new RecCache.CacheEntry(java.util.List.copyOf(value.items()),value.bucketTag()));
        }

        /** 最终清理在 finally 路径执行，异常不滞留占位。 */
        @Override public void close() {
            if(closed) return;
            closed=true;
            if(!leader) { task.waiting.decrementAndGet();return; }
            if(!task.done.isDone()) task.done.completeExceptionally(PersonalRequests.unavailable());
            if(running.remove(scope,task)) {
                users.computeIfPresent(scope.userId(), (id,count)->count==1?null:count-1);
                capacity.release();
            }
        }
    }
}
