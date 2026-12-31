package com.recsys.offline;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.persistence.mapper.jobs.JobRunMapper;
import com.recsys.offline.persistence.mapper.jobs.JobRunMapper.*;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.trace.StatusCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

/** 按不可变输入驱动短事务状态机，租约外的计算不得产生外部写入。 */
final class JobRunService {
    private static final Logger LOG = LoggerFactory.getLogger(JobRunService.class);
    private final JobDatabase db;
    private final JobRunMapper mapper;
    private final int leaseSeconds;
    private final Duration partTimeout;

    interface Work {
        Plan plan();
        List<Step> steps();
        /** 分区计算只读冻结输入，不占用运行账事务。 */
        String compute(String step, int part) throws Exception;
        /** 在受保护的最终事务内只写运行账所在库。失败整体回滚。 */
        void publish(UUID runId, List<Part> parts, long now);
    }

    /** 需要复核源数据的任务在接管时逐片只读校验，沿用旧巡检的恢复语义。 */
    interface VerifiedWork extends Work {
        void verifySaved(Part part) throws Exception;
        /** 事务外复核不可变文件。纯数据库检查点已在最终事务内逐项比对。 */
        default void verifyOutput(List<Part> parts) throws Exception {}
    }

    record Result(UUID runId, String state, long version) {}
    private record Claim(Result result, Lease lease) {}

    JobRunService(JobDatabase db, int leaseSeconds) {
        this(db, leaseSeconds, Duration.ofMinutes(10));
    }

    /** 限时针对单片独立计量，缩短租期只能加快检测，不能延长计算时限。 */
    JobRunService(JobDatabase db, int leaseSeconds, Duration partTimeout) {
        if (partTimeout == null || !partTimeout.isPositive()) throw invalid();
        this.partTimeout = partTimeout;
        this.db = db;
        this.mapper = db.sql.getMapper(JobRunMapper.class);
        if (leaseSeconds < 1 || leaseSeconds > 3600) throw invalid();
        this.leaseSeconds = leaseSeconds;
    }

    /** 登记和领取分开，控制台只能引用受控计划，不持有登记权。 */
    void register(Plan plan) {
        db.tx.executeWithoutResult(status -> {
            mapper.register(plan);
            if (!plan.equals(mapper.plan(plan.planId()))) throw invalid();
        });
    }

    /** 旧命令不能取消已经重新领取的运行，不删除原有分区和尝试。 */
    Result cancel(String planId, long expectedVersion) {
        return db.tx.execute(status -> {
            Run run = mapper.lock(planId);
            if (run == null || expectedVersion < 1) throw invalid();
            if ("CANCELLED".equals(run.state()) && run.version() == expectedVersion + 1) {
                return new Result(run.runId(), run.state(), run.version());
            }
            if (mapper.cancel(run.runId(), expectedVersion) != 1) throw invalid();
            mapper.haltSteps(run.runId(), "CANCELLED");
            owned(mapper.finishAttempt(run.runId(), run.fence(), "CANCELLED", null));
            return new Result(run.runId(), "CANCELLED", expectedVersion + 1);
        });
    }

    /** 每次调度独立跟踪，复用 XXL 线程时清空旧上下文并在退出时恢复调用方。 */
    Result execute(Work work, boolean resume, long expectedVersion, String trigger) {
        var before = MDC.getCopyOfContextMap();
        var span = GlobalOpenTelemetry.getTracer("recsys-offline").spanBuilder("offline.execute")
                .setNoParent().setAttribute("job.trigger", trigger).startSpan();
        var trace = span.getSpanContext();
        String traceId = trace.isValid() ? trace.getTraceId() : UUID.randomUUID().toString().replace("-", "");
        try (var ignored = span.makeCurrent()) {
            MDC.clear();
            MDC.put("traceId", traceId);
            Plan plan = work.plan();
            var steps = List.copyOf(work.steps());
            validate(steps);
            var claim = db.tx.execute(s -> claim(plan, steps, resume, expectedVersion, trigger, traceId));
            if (claim.lease() == null) return claim.result();
            var lease = claim.lease();
            span.setAttribute("job.run_id", lease.runId().toString()).setAttribute("job.fence", lease.fence());
            LOG.info("领取离线运行 run={} fence={} trigger={}", lease.runId(), lease.fence(), trigger);
            try {
                process(work, plan, steps, lease);
                return new Result(lease.runId(), "SUCCEEDED", claim.result().version() + 1);
            } catch (Exception failure) {
                var safe = JobFailures.publicFailure(failure);
                // 若提交响应丢失、已取消或已被接管，旧尝试不得覆盖数据库中的真实结果。
                try {
                    db.tx.executeWithoutResult(s -> {
                        if (mapper.renew(lease) == 0) return;
                        mapper.haltSteps(lease.runId(), "FAILED");
                        finish(lease, "FAILED", safe.errorCode().code());
                    });
                } catch (Exception markFailure) {
                    safe.addSuppressed(markFailure);
                }
                LOG.warn("离线运行中断 run={} fence={} code={}", lease.runId(), lease.fence(), safe.errorCode().code());
                throw safe;
            }
        } catch (RuntimeException failure) {
            span.setStatus(StatusCode.ERROR);
            throw failure;
        } finally {
            span.end();
            MDC.clear();
            if (before != null) MDC.setContextMap(before);
        }
    }

    private Claim claim(Plan plan, List<Step> steps, boolean resume, long version, String trigger, String trace) {
        if (!plan.equals(mapper.plan(plan.planId())) || (resume ? version <= 0 : version != 0)) throw invalid();
        if (!resume) mapper.create(UUID.randomUUID(), plan.planId());
        Run r = mapper.lock(plan.planId());
        if (r == null) throw invalid();
        if (r.leased()) throw new PublicErrorException(ErrorCode.JOB_ALREADY_RUNNING);
        if ("SUCCEEDED".equals(r.state())) return new Claim(new Result(r.runId(), r.state(), r.version()), null);
        if (r.version() != version || "CANCELLED".equals(r.state())) throw invalid();
        if (resume) {
            if ("RUNNING".equals(r.state())) owned(mapper.expire(r.runId()));
            mapper.reset(r.runId());
        } else {
            if (mapper.expand(r.runId(), steps) != steps.size()) throw invalid();
        }
        Lease lease = new Lease(r.runId(), r.fence() + 1, UUID.randomUUID(), leaseSeconds);
        owned(mapper.claim(lease));
        owned(mapper.attempt(lease, trigger, trace));
        return new Claim(new Result(r.runId(), "RUNNING", version + 1), lease);
    }

    private void process(Work work, Plan plan, List<Step> steps, Lease lease) throws Exception {
        List<Part> results;
        // 旧巡检保持原线程执行。冻结构建的计算和文件核验独立限时，结束后才进入最终事务。
        try (var executor = work instanceof VerifiedWork ? new LeasePartExecutor(lease.seconds(), partTimeout,
                () -> db.tx.executeWithoutResult(s -> owned(mapper.renew(lease)))) : null) {
            results = computeParts(work, plan, steps, lease, executor);
        }
        checkInterrupted();
        db.tx.executeWithoutResult(s -> {
            owned(mapper.renew(lease));
            if (mapper.remaining(lease.runId()) != 0 || !results.equals(mapper.checkpoints(lease.runId()))) throw invalid();
            work.publish(lease.runId(), results, mapper.epoch());
            checkInterrupted();
            finish(lease, "SUCCEEDED", null);
        });
    }

    private List<Part> computeParts(Work work, Plan plan, List<Step> steps, Lease lease,
                                    LeasePartExecutor executor) throws Exception {
        List<Part> saved = mapper.checkpoints(lease.runId());
        List<Part> results = new ArrayList<>();
        for (Step step : steps) {
            for (int i = 0; i < step.parts(); i++) {
                checkInterrupted();
                int part = i;
                if (results.size() < saved.size()) {
                    Part previous = saved.get(results.size());
                    if (!previous.equals(signed(plan, step.step(), part, previous.payload()))) throw invalid();
                    if (work instanceof VerifiedWork verified) {
                        db.tx.executeWithoutResult(s -> owned(mapper.renew(lease)));
                        executor.execute(() -> {
                            verified.verifySaved(previous);
                            return null;
                        });
                    }
                    results.add(previous);
                    continue;
                }
                db.tx.executeWithoutResult(s -> {
                    owned(mapper.renew(lease));
                    owned(mapper.beginPart(lease.runId(), step.step(), part));
                });
                String payload = executor == null ? work.compute(step.step(), part)
                        : executor.execute(() -> work.compute(step.step(), part));
                var result = signed(plan, step.step(), part, payload);
                checkInterrupted();
                db.tx.executeWithoutResult(s -> {
                    owned(mapper.renew(lease));
                    owned(mapper.save(lease, result));
                    owned(mapper.advance(lease.runId(), result));
                });
                results.add(result);
            }
        }
        checkInterrupted();
        var completed = List.copyOf(results);
        if (work instanceof VerifiedWork verified) {
            db.tx.executeWithoutResult(s -> owned(mapper.renew(lease)));
            executor.execute(() -> {
                verified.verifyOutput(completed);
                return null;
            });
        }
        return completed;
    }

    private void finish(Lease lease, String state, String code) {
        owned(mapper.finishAttempt(lease.runId(), lease.fence(), state, code));
        // 最后一条 SQL 再核对数据库时钟，连同已写入的结果一起决定提交或回滚。
        owned(mapper.finish(lease, state, code));
    }

    private static void checkInterrupted() {
        if (Thread.currentThread().isInterrupted()) throw new PublicErrorException(ErrorCode.JOB_INTERRUPTED);
    }

    static void validate(List<Step> steps) {
        if (steps.isEmpty() || steps.size()>64 || steps.stream().map(Step::step).distinct().count()!=steps.size()
                || steps.stream().anyMatch(s -> !s.step().matches("[A-Z][A-Z_0-9]{0,47}") || s.parts()<1 || s.parts()>1024)) {
            throw invalid();
        }
    }

    private static Part signed(Plan plan, String step, int part, String payload) {
        String content = plan.planId() + "|" + step + "|" + part + "|" + payload;
        return new Part(step, part, payload, hash(content.getBytes(StandardCharsets.UTF_8)));
    }

    static String hash(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static void owned(int count) {
        if (count != 1) throw new PublicErrorException(ErrorCode.JOB_LOCK_UNAVAILABLE);
    }

    private static PublicErrorException invalid() { return new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT); }
}
