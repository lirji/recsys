package com.recsys.ad;

import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** 纯候选单调截止。跨进程只传剩余时长，不发送本机时刻。 */
public final class AdDeadline {
    private static final ThreadLocal<AdDeadline> CURRENT = new ThreadLocal<>();
    private final LongSupplier clock;
    private final long end;

    private AdDeadline(long nanos, LongSupplier clock) {
        this.clock = clock;
        this.end = clock.getAsLong() + Math.max(0, nanos);
    }

    /** 入站时只计算一次，先给自然结果合并与响应预留时间。 */
    public static AdDeadline start(AdProperties.FeedCandidates config, long parentRemainingNanos) {
        return start(config, parentRemainingNanos, System::nanoTime);
    }

    static AdDeadline start(AdProperties.FeedCandidates config, long parent, LongSupplier clock) {
        int budget=config.getBudgetMs(), reserve=config.getReserveMs(), cap=config.getCapMs();
        if (budget<=reserve || reserve<0 || cap<=0) throw new IllegalArgumentException("候选时限配置非法");
        var ms=TimeUnit.MILLISECONDS;
        long usable=Math.min(Math.max(0,parent),ms.toNanos(budget))-ms.toNanos(reserve);
        return new AdDeadline(Math.min(usable,ms.toNanos(cap)),clock);
    }

    /** 远端收到的已是候选专用预算，不重复扣除响应预留。 */
    public static AdDeadline remaining(long nanos) { return new AdDeadline(nanos,System::nanoTime); }
    public static AdDeadline current() { return CURRENT.get(); }
    public long remainingNanos() { return Math.max(0,end-clock.getAsLong()); }
    public long remainingNanos(long stageCapMs) {
        return Math.min(remainingNanos(),TimeUnit.MILLISECONDS.toNanos(Math.max(0,stageCapMs)));
    }

    /** 不清除中断标志。迟到的纯候选不可进入冻结计划。 */
    public void check() {
        if (Thread.currentThread().isInterrupted()) throw new CompletionException(new InterruptedException());
        if (remainingNanos()==0) throw new CompletionException(new TimeoutException("广告候选时限耗尽"));
    }

    /** 只传播截止上下文，嵌套调用不得延长上游预算。 */
    public <T> T call(Supplier<T> action) {
        var previous=CURRENT.get();
        var effective=previous!=null && previous.remainingNanos()<remainingNanos()?previous:this;
        effective.check();
        CURRENT.set(effective);
        try {
            T result=action.get();
            effective.check();
            return result;
        } finally {
            if(previous==null) CURRENT.remove(); else CURRENT.set(previous);
        }
    }
}
