package com.recsys.ad;

import com.recsys.common.ad.AdCandidate;
import io.micrometer.core.instrument.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;

/** 独立的四路纯候选并发，按提交顺序合并。任务真正退出后才更新在途指标。 */
final class AdRecallLanes implements AutoCloseable {
    enum Route { KEYWORD, SEMANTIC, PERSONAL, HOT }
    private final Map<Route,AdLane> lanes=new EnumMap<>(Route.class);
    private final MeterRegistry metrics;
    private final long queueNanos;
    private final int routeMs;
    final AdCandidateReads reads;

    AdRecallLanes(AdProperties.Lanes config,MeterRegistry metrics,AdCandidateReads reads) {
        int workers=config.getWorkers(),pending=config.getPending();
        if(workers<1 || workers>16 || pending<0 || pending>64 || config.getQueueMs()<=0)
            throw new IllegalArgumentException("广告通道容量或排队预算非法");
        this.metrics=metrics;
        this.reads=reads;
        routeMs=config.getRouteMs();
        queueNanos=TimeUnit.MILLISECONDS.toNanos(config.getQueueMs());
        for(var route:Route.values()) {
            var lane=new AdLane("ad-pure-"+route.name().toLowerCase(Locale.ROOT),workers,pending);
            lanes.put(route,lane);
            var tags=Tags.of("route",route.name());
            metrics.gauge("recsys.ad.lane.running",tags,lane,AdLane::running);
            metrics.gauge("recsys.ad.lane.queued",tags,lane,AdLane::queued);
        }
    }

    private void count(Route route,String status) {
        metrics.counter("recsys.ad.lane.request","route",route.name(),"status",status).increment();
    }

    private CompletableFuture<List<AdCandidate>> start(long user,Route route,AdDeadline deadline,
                                                        Supplier<List<AdCandidate>> work) {
        long submitted=System.nanoTime();
        deadline.check();
        try {
            var result=lanes.get(route).submit(user,()->{
                long waited=System.nanoTime()-submitted;
                metrics.timer("recsys.ad.lane.wait","route",route.name()).record(waited,TimeUnit.NANOSECONDS);
                try {
                    if(waited>=queueNanos) throw new CompletionException(new TimeoutException());
                    return deadline.call(work);
                } finally {
                    metrics.counter("recsys.ad.lane.exited","route",route.name()).increment();
                }
            });
            result.whenComplete((items,error)->count(route,error==null?(items.isEmpty()?"empty":"hit"):
                    error instanceof CancellationException || error.getCause() instanceof TimeoutException?"timeout":
                    error instanceof RejectedExecutionException?"rejected":"error"));
            return result;
        } catch(RejectedExecutionException full) {
            count(route,"rejected");
            return CompletableFuture.failedFuture(full);
        }
    }

    List<AdCandidate> collect(long user,Map<Route,Supplier<List<AdCandidate>>> work) {
        if(work.isEmpty()) return List.of();
        var parent=AdDeadline.current();
        var deadline=AdDeadline.remaining(parent.remainingNanos(routeMs));
        var tasks=new ArrayList<CompletableFuture<List<AdCandidate>>>();
        try {
            for(var e:work.entrySet()) tasks.add(start(user,e.getKey(),deadline,e.getValue()));
            try {
                CompletableFuture.allOf(tasks.toArray(CompletableFuture[]::new))
                        .get(deadline.remainingNanos(),TimeUnit.NANOSECONDS);
            } catch(ExecutionException failure) {
                // 有健康的非空路时可保留它，故障加空集不能伪装成无可用广告。
            } catch(InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new CompletionException(interrupted);
            } catch(TimeoutException timeout) {
                // 路由预算先于总预算耗尽时只保留及时完成的健康路径。
                for(var task:tasks) if(!task.isDone()) task.cancel(false);
            }
            parent.check();
            var merged=new LinkedHashMap<Long,AdCandidate>();
            for(var task:tasks) if(!task.isCompletedExceptionally())
                task.join().forEach(row->JdbcAdRecallService.mergeKeep(merged,row));
            if(merged.isEmpty()) {
                if(tasks.stream().anyMatch(CompletableFuture::isCancelled))
                    throw new CompletionException(new TimeoutException("纯召回超时"));
                tasks.forEach(CompletableFuture::join);
            }
            return List.copyOf(merged.values());
        } finally {
            for(var task:tasks) if(!task.isDone()) task.cancel(false);
        }
    }

    @Override public void close() {
        lanes.values().forEach(AdLane::close);
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
        try {
            for(var lane:lanes.values()) if(!lane.awaitExit(Math.max(0,end-System.nanoTime())))
                throw new IllegalStateException("广告纯读通道未排空");
        } catch(InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("广告通道排空被中断",e);
        }
    }
}
