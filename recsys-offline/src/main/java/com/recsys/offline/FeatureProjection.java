package com.recsys.offline;

import com.recsys.common.constant.FeatureRelease;
import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.common.feature.FeatureSchema;
import com.recsys.offline.persistence.mapper.jobs.DatasetBuildMapper.Receipt;
import com.recsys.offline.persistence.mapper.jobs.FeatureGenerationMapper;
import com.recsys.offline.persistence.mapper.jobs.FeatureGenerationMapper.Entry;
import com.recsys.offline.persistence.mapper.jobs.FeatureGenerationMapper.Spec;
import com.recsys.offline.persistence.mapper.jobs.JobRunMapper.Part;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static com.recsys.offline.ReleaseAuditPlan.require;

/** 已核验的冻结评分全量投影。只生成待验代，永不读写活动指针。 */
final class FeatureProjection {
    private final JobDatabase db;
    private final FeatureGenerationMapper ledger;
    private final Environment env;

    FeatureProjection(JobDatabase db, Environment env) {
        this.db = db;
        this.ledger = db.sql.getMapper(FeatureGenerationMapper.class);
        this.env = env;
    }

    /** 位点由已验签的 FEATURES 页顺序和事件数决定，不接受调用方自报数量。 */
    void stage(DatasetBuildPlan plan, DatasetBuildWork work, Receipt receipt, List<Part> parts,
               LeasePartExecutor reader) throws Exception {
        var pin = work.plan().planId();
        var watermark = ledger.watermark(plan.scope(), pin);
        require(watermark != null);
        var fields = plan.dimensions() == 5 ? FeatureSchema.BASIC : FeatureSchema.EXTENDED;
        var offsets = new StringBuilder("ratings-by-time-row/v1");
        int cursor = 0;
        for (var part : parts) {
            if (!DatasetSampleBuild.FEATURES.equals(part.step())) continue;
            var evidence = ReleaseAuditPlan.JSON.readValue(part.payload(), DatasetSampleBuild.Evidence.class);
            require(evidence.rows() > 0 && evidence.dimensions() == plan.dimensions());
            offsets.append('|').append(cursor).append('-');
            cursor = Math.addExact(cursor, evidence.rows());
            offsets.append(cursor).append('/').append(part.digest());
        }
        var revisions = reader.execute(() -> FeatureRevisions.read(ledger, plan, watermark, offsets));
        String calculation = watermark == 0 ? "full-stats-v1|" : "full-stats-v2-revisions|";
        var spec = new Spec(plan.scope(), pin, receipt.runId(), receipt.manifestSha(),
                hash("rating-v2|" + String.join("|", fields)), hash(calculation + FeedbackSampleManifest.POLICY_SHA),
                plan.cutoff() * 1000L, hash(offsets.toString()), watermark);
        var data = reader.execute(() -> DatasetFeaturesJob.aggregate(work.source().dictionary(),
                plan.datasetId(), plan.cutoff(), false, null, revisions));
        revisions.verify(cursor);
        String host = env.getProperty("DATASET_REDIS_HOST", "");
        int port = env.getProperty("DATASET_REDIS_PORT", Integer.class, 0);
        require(!host.isBlank() && port > 0 && port <= 65535);
        var config = new RedisStandaloneConfiguration(host, port);
        var password = env.getProperty("DATASET_REDIS_PASSWORD", "");
        if (!password.isEmpty()) config.setPassword(password);
        // 只有调度线程可领取和提交。即使超时的 Redis 写入继续，旧线程也不能补记成功。
        var candidate = UUID.randomUUID();
        Entry entry = db.tx.execute(status -> {
            authorized(spec);
            ledger.claim(spec, candidate);
            return ledger.current(spec);
        });
        require(entry != null);
        var release = new FeatureRelease(spec.scope(), entry.generation());
        var sealed = reader.execute(() -> materialize(config, release, plan, data, revisions, candidate.equals(entry.generation())));
        if (sealed == null) {
            // 未封存前不得接管同一代。超时仅放弃原代，重新领取必须使用新 UUID。
            if ("BUILDING".equals(entry.state())) {
                if (!entry.overdue()) throw new PublicErrorException(ErrorCode.JOB_ALREADY_RUNNING);
                ledger.abandon(spec.scope(), entry.generation());
            }
            throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID);
        }
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        db.tx.executeWithoutResult(status -> {
            authorized(spec);
            ledger.finish(spec, entry.generation(), sealed.digest(), sealed.expires());
            var saved = ledger.current(spec);
            require(saved != null && "BACKFILLED".equals(saved.state()) && entry.generation().equals(saved.generation())
                    && sealed.digest().equals(saved.manifestSha()) && sealed.expires().equals(saved.expires()));
        });
        LoggerFactory.getLogger(FeatureProjection.class).info("待验特征已核对 run={} release={} manifest={} rows={}",
                spec.runId(), release.id(), sealed.digest(), data.rows());
    }

    private record Sealed(String digest, Long expires) {}

    /** 独占连接的生命周期跟随计算线程，超时返回不能提前释放仍在使用的资源。 */
    private static Sealed materialize(RedisStandaloneConfiguration config, FeatureRelease release,
                                      DatasetBuildPlan plan, DatasetFeaturesJob.Data data, FeatureRevisions revisions, boolean fresh) throws Exception {
        var factory = new LettuceConnectionFactory(config);
        try {
            factory.afterPropertiesSet();
            factory.start();
            var redis = new StringRedisTemplate(factory);
            var publisher = new FeaturePublisher(redis);
            if (fresh) publisher.stage(release, plan.datasetId(), plan.cutoff(), data);
            // 已写完但未确认的代只能读回，不能补写缺片。
            String manifest = redis.opsForValue().get(release.manifest());
            if (manifest == null) return null;
            publisher.verify(release, plan.datasetId(), plan.cutoff(), data);
            publisher.verifyAbsences(release, revisions.absentKeys(data));
            Long expires = redis.execute(new DefaultRedisScript<>("""
                    if redis.call('GET',KEYS[1]) ~= ARGV[1] then return -1 end
                    return redis.call('EXPIRETIME',KEYS[1])
                    """, Long.class), List.of(release.manifest()), manifest);
            require(expires != null && expires > 0);
            return new Sealed(hash(manifest), expires);
        } finally {
            factory.destroy();
        }
    }

    private void authorized(Spec spec) {
        require(Long.valueOf(spec.watermark()).equals(ledger.watermark(spec.scope(), spec.planId())));
    }

    private static String hash(String value) {
        return JobRunService.hash(value.getBytes(StandardCharsets.UTF_8));
    }
}
