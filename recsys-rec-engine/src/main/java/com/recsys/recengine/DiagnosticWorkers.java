package com.recsys.recengine;

import com.recsys.common.error.ErrorCode;
import com.recsys.platform.web.PublicHttpException;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;
import static com.recsys.recengine.DiagnosticComparisons.*;

/** 专用计算池。只投递冻结的输入，不传身份、事务或请求对象。迟到的原生调用仍占用实际线程。 */
final class DiagnosticWorkers implements AutoCloseable {
    private final ThreadPoolExecutor pool;
    private final long budget;

    DiagnosticWorkers(int threads, long timeoutMs) {
        if (threads < 1 || threads > 16 || timeoutMs < 1 || timeoutMs > 10_000)
            throw new IllegalArgumentException("诊断并发或时限超出范围");
        budget = TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        pool = new ThreadPoolExecutor(threads, threads, 30, TimeUnit.SECONDS, new SynchronousQueue<>(),
                Thread.ofPlatform().daemon().inheritInheritableThreadLocals(false).name("diagnostic-side-",0).factory(),
                new ThreadPoolExecutor.AbortPolicy());
        pool.allowCoreThreadTimeOut(true);
    }

    /** 先提交整批，再按同一截止点收集。即使首侧耗尽预算，也能取到另一侧已完成的结果。 */
    List<Side> run(List<String> strategies, String input, Function<String,Side> compute) {
        long start = System.nanoTime();
        long deadline = start + budget;
        var jobs = new ArrayList<Future<Side>>();
        try {
            for (String strategy : strategies) {
                try {
                    jobs.add(pool.submit(() -> {
                        if (deadline - System.nanoTime() <= 0) return timeout(strategy,input);
                        Side side;
                        try {
                            side = compute.apply(strategy);
                        } catch (RuntimeException | LinkageError failure) {
                            side = failed(strategy,input,"UNAVAILABLE","COMPUTE_FAILED",System.nanoTime()-start);
                        }
                        return deadline - System.nanoTime() <= 0 ? timeout(strategy,input) : side;
                    }));
                } catch (RejectedExecutionException busy) {
                    jobs.add(CompletableFuture.completedFuture(failed(strategy,input,"REJECTED","CAPACITY",0)));
                }
            }
            var results = new ArrayList<Side>();
            for (int i=0; i<jobs.size(); i++) {
                var job = jobs.get(i);
                try {
                    results.add(job.get(Math.max(0,deadline-System.nanoTime()),TimeUnit.NANOSECONDS));
                } catch (TimeoutException late) {
                    job.cancel(true);
                    results.add(timeout(strategies.get(i),input));
                } catch (ExecutionException failed) {
                    throw new PublicHttpException(ErrorCode.SERVICE_UNAVAILABLE);
                }
            }
            // 整批未取得任何计算槽时按请求过载返回，只有部分拒绝时才返回分侧证据。
            if (results.stream().allMatch(side -> "REJECTED".equals(side.status())))
                throw new PublicHttpException(ErrorCode.TOO_MANY_REQUESTS);
            return List.copyOf(results);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new PublicHttpException(ErrorCode.SERVICE_UNAVAILABLE);
        } finally {
            for (var job : jobs) if (!job.isDone()) job.cancel(true);
        }
    }

    private Side timeout(String strategy,String input) {
        return failed(strategy,input,"TIMEOUT","DEADLINE",budget);
    }

    private static Side failed(String strategy,String input,String status,String reason,long elapsed) {
        return new Side(strategy,"none",status,reason,null,input,List.of(new Stage("COMPUTE",elapsed/1_000_000d)),List.of());
    }

    /** 停止接收任务，再给在途推理一个批次的退出时间。 */
    @Override public void close() {
        pool.shutdown();
        try {
            if (!pool.awaitTermination(budget,TimeUnit.NANOSECONDS)) pool.shutdownNow();
        } catch (InterruptedException interrupted) {
            pool.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
