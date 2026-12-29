package com.recsys.ad.trade;

import io.micrometer.core.instrument.MeterRegistry;
import java.util.concurrent.*;
import java.util.function.IntSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/** 停止签发后独立续办。慢渠道、迟到归因、日切和事件分别调度，任何一类失败都不跳过其余义务。 */
public final class PilotWorker implements SmartLifecycle {
    private static final Logger LOG=LoggerFactory.getLogger(PilotWorker.class);
    private final PilotSettlement settlement;
    private final FinanceCommandService finance;
    private final ConversionAttributionService conversions;
    private final MeterRegistry metrics;
    private final PilotSettlement.Sink sink;
    private volatile ScheduledExecutorService executor;
    private long cursor;

    PilotWorker(PilotSettlement settlement,FinanceCommandService finance,ConversionAttributionService conversions,
                MeterRegistry metrics,PilotSettlement.Sink sink) {
        this.settlement=settlement;
        this.finance=finance;
        this.conversions=conversions;
        this.metrics=metrics;
        this.sink=sink;
    }

    /** 只读数据库中的待执行义务，不从本地时间或缓存推断成功。 */
    @Override public synchronized void start() {
        if(isRunning()) return;
        executor=Executors.newScheduledThreadPool(sink==null?4:5,
                Thread.ofPlatform().daemon().name("pilot-recovery-",0).factory());
        schedule("expiration",1000,()->settlement.expire(32));
        schedule("funds",1000,()->finance.drain(16));
        schedule("attribution",400,()->conversions.drain(32));
        schedule("period",30000,()->{
            var batch=finance.reconcile(cursor,24);
            cursor=batch.cursor();
            metrics.counter("recsys.ad.pilot.period","state","open").increment(batch.pending());
            return batch.closed();
        });
        // 单批最多 3 条，每条阻塞上限低于 7 秒，保留 30 秒租约内的确认余量。
        if(sink!=null) schedule("facts",200,()->settlement.deliver(3,sink));
    }

    private void schedule(String task,long delay,IntSupplier step) {
        executor.scheduleWithFixedDelay(()->{
            if(!isRunning() || Thread.currentThread().isInterrupted()) return;
            try {
                int completed=step.getAsInt();
                metrics.counter("recsys.ad.pilot.completed","task",task).increment(completed);
            } catch(RuntimeException failure) {
                metrics.counter("recsys.ad.pilot.failed","task",task).increment();
                LOG.warn("pilot recovery task={} type={}",task,failure.getClass().getSimpleName());
            }
        },0,delay,TimeUnit.MILLISECONDS);
    }

    /** 终止本地轮询，未确认的事实保留原编号，下一实例接管。 */
    @Override public synchronized void stop() {
        if(executor==null) return;
        executor.shutdownNow();
        try {executor.awaitTermination(3,TimeUnit.SECONDS);}
        catch(InterruptedException interrupted) {Thread.currentThread().interrupt();}
        executor=null;
    }

    /** 只反映本地轮询状态，资金是否结清以账本为准。 */
    @Override public boolean isRunning() {
        var current=executor;
        return current!=null && !current.isShutdown();
    }
}
