package com.recsys.recall.execution;

import io.micrometer.core.instrument.MeterRegistry;
import java.util.*;
import java.util.concurrent.*;

/** 搜索独立限额。无排队，超时后仍占用真正工作的槽位，其他通道继续使用自己的时限。 */
public final class SearchExecution implements AutoCloseable {
    public enum Route { LEXICAL, SEMANTIC, VISUAL, RERANK, SUGGEST }
    public enum Status { OK, REJECTED, FAILED, TIMEOUT, OFF, INTERRUPTED }
    public record Result<T>(Status status,T value) {
        /** 只有按时返回的非空对象可用，空列表属于成功结果。 */
        public boolean usable() { return status==Status.OK; }
    }
    private final Map<Route,ThreadPoolExecutor> pools=new EnumMap<>(Route.class);
    private final MeterRegistry meters;

    /** 固定低基数指标。整个查询期间不得把文本、图片、主体或物品写入指标。 */
    public SearchExecution(MeterRegistry meters) {
        this.meters=Objects.requireNonNull(meters);
        for(Route route:Route.values()) {
            int count=switch(route) {
                case LEXICAL, SEMANTIC, SUGGEST -> 2;
                case VISUAL, RERANK -> 1;
            };
            pools.put(route,RecallExecution.pool("search-"+route.name().toLowerCase(Locale.ROOT),count,0,meters));
        }
    }

    /** 提交时间与完成时间都用同一单调时钟。null 代表本次未选择该能力。 */
    public <T> Attempt<T> submit(Route route,long deadline,Callable<T> work) {
        if(work==null) return new Attempt<>(route,null,Status.OFF);
        if(Thread.currentThread().isInterrupted()) return new Attempt<>(route,null,Status.INTERRUPTED);
        if(System.nanoTime()>=deadline) return new Attempt<>(route,null,Status.TIMEOUT);
        var owner=pools.get(route);
        var task=new RecallExecution.Task<>(owner,deadline,work,()->{});
        try {
            owner.execute(task);
            return new Attempt<>(route,task,null);
        } catch(RejectedExecutionException exhausted) {
            task.cancel(false);
            return new Attempt<>(route,null,Status.REJECTED);
        }
    }

    /** 一个调用方按需等候，超时和中断均撤销未完成工作。 */
    public final class Attempt<T> implements AutoCloseable {
        private final Route route;
        private final RecallExecution.Task<T> task;
        private final Status skipped;
        private Result<T> result;
        Attempt(Route route,RecallExecution.Task<T> task,Status skipped) {
            this.route=route;
            this.task=task;
            this.skipped=skipped;
        }
        /** 等候其他通道造成的晚读取不影响已准时完成的结果。 */
        public Result<T> await() {
            if(result!=null) return result;
            if(skipped!=null) return finish(skipped,null);
            if(Thread.currentThread().isInterrupted()) return finish(Status.INTERRUPTED,null);
            try {
                T item=task.get(Math.max(0,task.deadline-System.nanoTime()),TimeUnit.NANOSECONDS);
                if(task.completedAt()>task.deadline) return finish(Status.TIMEOUT,null);
                return item==null?finish(Status.FAILED,null):finish(Status.OK,item);
            } catch(InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return finish(Status.INTERRUPTED,null);
            } catch(ExecutionException failure) {
                // 先等其他路时，超时任务可能已异常结束。以任务完成时刻为准，避免读取顺序改变降级归因。
                boolean timedOut=task.completedAt()>task.deadline || failure.getCause() instanceof TimeoutException;
                return finish(timedOut?Status.TIMEOUT:Status.FAILED,null);
            } catch(TimeoutException failure) {
                return finish(Status.TIMEOUT,null);
            } catch(CancellationException cancelled) {
                return finish(Status.FAILED,null);
            } finally { close(); }
        }

        private Result<T> finish(Status status,T value) {
            close();
            meters.counter("recsys.search.attempt","route",route.name(),"outcome",status.name()).increment();
            return result=new Result<>(status,value);
        }

        @Override public void close() {
            if(task!=null && !task.isDone()) task.cancel(true);
        }
    }

    /** 进程关闭时中断所有独立执行器。 */
    @Override public void close() { pools.values().forEach(RecallExecution::stop); }
}
