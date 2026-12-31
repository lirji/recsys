package com.recsys.offline;

import com.recsys.common.constant.RedisKeys;
import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.common.job.JobState;
import com.recsys.common.job.JobStatusRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.ApplicationArguments;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.time.Duration;
import java.util.UUID;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 作业 run-dag(E5):按<b>依赖 DAG 拓扑序</b>串行执行一组离线作业,<b>断一环即止</b>(不让下游用陈旧数据),
 * 配 Redis 分布式锁防并发重跑,并把每个作业的成功/失败 + 时间戳记到 Redis 供巡检。
 *
 * <p>替代"手动逐个 {@code --job=...}"的裸跑:40+ 作业彼此有依赖(如 user-embedding 依赖 backfill-embedding),
 * 手动漏跑/错序会让下游静默产出陈旧结果。本作业用声明式 {@link #DEPS} + {@link Dag} 拓扑规划保证顺序与完整性。
 *
 * <p>用法:
 * <pre>
 *   --job=run-dag --pipeline=full        # 预置管线(recall/ranking/full/quality)
 *   --job=run-dag --targets=hot,idf      # 指定目标(自动补齐传递依赖)
 *   --job=run-dag --pipeline=full --dry-run   # 只打印计划不执行
 * </pre>
 * 传给各子作业的是同一 {@link ApplicationArguments}(全局旗标如 --topn/--max-ts 一并生效)。
 */
@Component
public class DagJob implements OfflineJob {

    private static final Logger log = LoggerFactory.getLogger(DagJob.class);
    private static final String LOCK_KEY = "job:dag:lock";
    private static final Duration LOCK_TTL = Duration.ofHours(6);
    private static final Duration STATUS_TTL = Duration.ofDays(7);
    // 单机 Redis 上比较持有者与写入必须原子完成，不能先 GET 再 DEL/SET。
    private static final DefaultRedisScript<Long> RELEASE = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
            return redis.call('DEL', KEYS[1])
            """, Long.class);
    private static final DefaultRedisScript<Long> PUBLISH = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
            redis.call('SET', KEYS[2], ARGV[2], 'PX', ARGV[3])
            return 1
            """, Long.class);
    private static final DefaultRedisScript<Long> RENEW = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
            return redis.call('PEXPIRE', KEYS[1], ARGV[2])
            """, Long.class);


    /** 作业 → 直接依赖(缺项=无依赖)。口径参照 CLAUDE.md 的引导顺序。 */
    private static final Map<String, List<String>> DEPS = Map.ofEntries(
            Map.entry("import-behavior", List.of("import-items")),
            Map.entry("backfill-embedding", List.of("import-items")),
            Map.entry("user-embedding", List.of("import-behavior", "backfill-embedding")),
            Map.entry("item-cf", List.of("import-behavior")),
            Map.entry("user-cf", List.of("import-behavior")),
            Map.entry("swing", List.of("import-behavior")),
            Map.entry("hot", List.of("import-behavior")),
            Map.entry("idf", List.of("import-items")),
            Map.entry("build-features", List.of("import-behavior")),
            Map.entry("gen-samples", List.of("build-features")),
            Map.entry("gen-samples-mt", List.of("import-behavior")),
            Map.entry("data-quality", List.of("backfill-embedding", "user-embedding", "hot")));

    /** 预置管线:目标作业集(传递依赖由 Dag 自动补齐)。 */
    private static final Map<String, List<String>> PIPELINES = Map.of(
            "recall", List.of("user-embedding", "item-cf", "user-cf", "swing", "hot", "idf"),
            "ranking", List.of("gen-samples", "gen-samples-mt"),
            "full", List.of("user-embedding", "item-cf", "user-cf", "swing", "hot", "idf",
                    "gen-samples", "gen-samples-mt", "data-quality"),
            "quality", List.of("data-quality"));

    private final ObjectProvider<List<OfflineJob>> jobsProvider;  // lazy:避免与自身循环依赖
    private final ObjectProvider<StringRedisTemplate> redisProvider;

    public DagJob(ObjectProvider<List<OfflineJob>> jobsProvider,
                  ObjectProvider<StringRedisTemplate> redisProvider) {
        this.jobsProvider = jobsProvider;
        this.redisProvider = redisProvider;
    }

    @Override
    public String name() {
        return "run-dag";
    }

    /** 失败必须停止下游并传播；计划校验和锁确认先于任何业务副作用。 */
    @Override
    public void run(ApplicationArguments args) throws Exception {
        List<String> order = plan(args);
        Map<String, OfflineJob> byName = jobsByName();
        if (order.stream().anyMatch(n -> !byName.containsKey(n))) {
            throw new PublicErrorException(ErrorCode.JOB_UNKNOWN);
        }
        log.info("run-dag 计划({} 个作业,拓扑序):{}", order.size(), order);
        if (args.containsOption("dry-run")) {
            log.info("--dry-run:仅打印计划,不执行");
            return;
        }
        StringRedisTemplate redis = redisProvider.getIfAvailable();
        String owner = UUID.randomUUID().toString();
        acquireLock(redis, owner);
        try {
            execute(order, byName, redis, args, owner);
        } finally {
            releaseLock(redis, owner);
        }
    }

    private void execute(List<String> order, Map<String, OfflineJob> byName,
                         StringRedisTemplate redis, ApplicationArguments args, String owner) {
        for (int i = 0; i < order.size(); i++) {
            // 每步执行前重新核验，租约丢失后不得继续启动下游。
            renew(redis, owner);
            String name = order.get(i);
            log.info("──[{}/{}] 执行作业 {} ─────────────", i + 1, order.size(), name);
            long t0 = System.currentTimeMillis();
            try {
                byName.get(name).run(args);
            } catch (Exception failure) {
                var safe = JobFailures.publicFailure(failure);
                recordStatus(redis, owner, name, JobState.FAIL, safe.errorCode());
                recordSkipped(order.subList(i + 1, order.size()), redis, owner);
                log.error("{} job={}", safe.errorCode().displayMessage(), name);
                throw safe;
            }
            // 状态和业务效果并非一个事务；写状态失败只能停止后续，不能声称业务未执行。
            if (!recordStatus(redis, owner, name, JobState.OK, null)) {
                recordSkipped(order.subList(i + 1, order.size()), redis, owner);
                throw new PublicErrorException(ErrorCode.JOB_STATUS_WRITE_FAILED);
            }
            log.info("{} 完成({} ms)", name, System.currentTimeMillis() - t0);
        }
        log.info("run-dag 全部完成:{}", order);
    }

    private void recordSkipped(List<String> skipped, StringRedisTemplate redis, String owner) {
        for (String name : skipped) recordStatus(redis, owner, name, JobState.SKIPPED, ErrorCode.JOB_DEPENDENCY_FAILED);
    }

    /** 纯预检，验证整个依赖闭包后才允许取锁或调用子任务。 */
    static List<String> plan(ApplicationArguments args) {
        List<String> targets = resolveTargets(args);
        if (targets.isEmpty()) throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
        List<String> order;
        try {
            order = Dag.plan(targets, DEPS);
        } catch (IllegalStateException cycle) {
            throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT, cycle);
        }
        PipelineCatalog.checkPlan(order, args.containsOption("targets") ? targets : List.of());
        return order;
    }

    private static List<String> resolveTargets(ApplicationArguments args) {
        if (args.containsOption("targets")) {
            String raw = option(args, "targets", null);
            List<String> out = new ArrayList<>();
            for (String t : raw.split(",")) if (!t.isBlank()) out.add(t.trim());
            return out;
        }
        return PIPELINES.getOrDefault(option(args, "pipeline", "full").trim(), List.of());
    }

    private static String option(ApplicationArguments args, String key, String fallback) {
        if (!args.containsOption(key)) return fallback;
        List<String> values = args.getOptionValues(key);
        if (values == null || values.size() != 1 || values.get(0).isBlank()) {
            throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
        }
        return values.get(0);
    }

    private Map<String, OfflineJob> jobsByName() {
        Map<String, OfflineJob> m = new HashMap<>();
        for (OfflineJob j : jobsProvider.getObject()) {
            if (!"run-dag".equals(j.name())) {   // 排除自身,避免递归
                m.put(j.name(), j);
            }
        }
        return m;
    }

    // 锁与状态均需可确认；缺少Redis时在执行前拒绝，不无锁运行后报成功。
    private void acquireLock(StringRedisTemplate redis, String owner) {
        if (redis == null) throw new PublicErrorException(ErrorCode.JOB_LOCK_UNAVAILABLE);
        Boolean acquired;
        try {
            acquired = redis.opsForValue().setIfAbsent(LOCK_KEY, owner, LOCK_TTL);
        } catch (RuntimeException failure) {
            throw new PublicErrorException(ErrorCode.JOB_LOCK_UNAVAILABLE, failure);
        }
        if (acquired == null) throw new PublicErrorException(ErrorCode.JOB_LOCK_UNAVAILABLE);
        if (!acquired) throw new PublicErrorException(ErrorCode.JOB_ALREADY_RUNNING);
    }

    private void renew(StringRedisTemplate redis, String owner) {
        Long renewed;
        try {
            renewed = redis.execute(RENEW, List.of(LOCK_KEY), owner, Long.toString(LOCK_TTL.toMillis()));
        } catch (RuntimeException failure) {
            throw new PublicErrorException(ErrorCode.JOB_LOCK_UNAVAILABLE, failure);
        }
        if (!Long.valueOf(1).equals(renewed)) throw new PublicErrorException(ErrorCode.JOB_LOCK_UNAVAILABLE);
    }

    private void releaseLock(StringRedisTemplate redis, String owner) {
        try {
            redis.execute(RELEASE, List.of(LOCK_KEY), owner);
        } catch (RuntimeException failure) {
            // 释放失败仅说明锁可能保留到原TTL，不能撤销已经发生的业务效果。
            log.warn("{} failureType={}", ErrorCode.JOB_LOCK_RELEASE_FAILED.displayMessage(), failure.getClass().getSimpleName());
        }
    }

    private boolean recordStatus(StringRedisTemplate redis, String owner, String job, JobState state, ErrorCode code) {
        try {
            return Long.valueOf(1).equals(redis.execute(PUBLISH, List.of(LOCK_KEY, RedisKeys.jobStatus(job)),
                    owner, JobStatusRecord.now(state, code).encoded(), Long.toString(STATUS_TTL.toMillis())));
        } catch (RuntimeException failure) {
            log.warn("{} job={} failureType={}", ErrorCode.JOB_STATUS_WRITE_FAILED.displayMessage(), job, failure.getClass().getSimpleName());
            return false;
        }
    }
}
