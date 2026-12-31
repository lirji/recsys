package com.recsys.offline;

import com.recsys.common.constant.FeatureRelease;
import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.common.feature.FeatureSchema;
import com.recsys.offline.persistence.mapper.jobs.DatasetBuildMapper.Receipt;
import com.recsys.offline.persistence.mapper.jobs.FeatureGenerationMapper;
import com.recsys.offline.persistence.mapper.jobs.FeatureGenerationMapper.Entry;
import com.recsys.offline.persistence.mapper.jobs.FeatureGenerationMapper.Base;
import com.recsys.offline.DatasetFeaturesJob.Data;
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

/** 已核验的冻结评分全量或增量投影。只生成待验代，永不读写活动指针。 */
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
        String definition = hash("rating-v2|" + String.join("|", fields));
        var base = baseline(plan, watermark, definition);
        if (base != null) offsets.append("|delta-ratings-v1|").append(plan.baseRelease()).append('|')
                .append(base.manifestSha()).append('|').append(plan.fromOffset()).append('|').append(plan.toOffset());
        var spec = new Spec(plan.scope(), pin, receipt.runId(), receipt.manifestSha(),
                definition, calculation(watermark), plan.cutoff() * 1000L, hash(offsets.toString()), watermark);
        String host = env.getProperty("DATASET_REDIS_HOST", "");
        int port = env.getProperty("DATASET_REDIS_PORT", Integer.class, 0);
        require(!host.isBlank() && port > 0 && port <= 65535);
        var config = new RedisStandaloneConfiguration(host, port);
        var password = env.getProperty("DATASET_REDIS_PASSWORD", "");
        if (!password.isEmpty()) config.setPassword(password);
        final int expected = cursor;
        var audit = new RatingParity.Input(work.source(), revisions.copy(), expected);
        var prepared = reader.execute(() -> prepare(config, plan, work.source(), revisions, expected, base));
        // 只有调度线程可领取和提交。即使超时的 Redis 写入继续，旧线程也不能补记成功。
        var candidate = UUID.randomUUID();
        Entry entry = db.tx.execute(status -> {
            authorized(spec);
            require(java.util.Objects.equals(base, baseline(plan, watermark, definition)));
            ledger.claim(spec, candidate);
            return ledger.current(spec);
        });
        require(entry != null);
        var release = new FeatureRelease(spec.scope(), entry.generation());
        var sealed = reader.execute(() -> materialize(config, release, plan, prepared, revisions,
                audit, candidate.equals(entry.generation())));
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
            require(java.util.Objects.equals(base, baseline(plan, watermark, definition)));
            ledger.finish(spec, entry.generation(), sealed.digest(), sealed.expires());
            var saved = ledger.current(spec);
            require(saved != null && "BACKFILLED".equals(saved.state()) && entry.generation().equals(saved.generation())
                    && sealed.digest().equals(saved.manifestSha()) && sealed.expires().equals(saved.expires()));
        });
        LoggerFactory.getLogger(FeatureProjection.class).info("待验特征已核对 run={} release={} manifest={} rows={}",
                spec.runId(), release.id(), sealed.digest(), prepared.data().rows());
    }

    private static String calculation(long watermark) {
        String version = watermark == 0 ? "full-stats-v1|" : "full-stats-v2-revisions|";
        return hash(version + FeedbackSampleManifest.POLICY_SHA);
    }

    /** 基代必须属于更早的样本修订。计划自带起止位点，不从 active 猜测。 */
    private Base baseline(DatasetBuildPlan plan, long watermark, String definition) {
        if (!plan.incremental()) return null;
        require(plan.toOffset() - 1 == watermark);
        var release = FeatureRelease.parse(plan.baseRelease());
        var base = ledger.base(plan.scope(), release.generation(), plan.datasetId(), plan.revision(),
                plan.cutoff() * 1000L, plan.fromOffset() - 1, definition);
        require(base != null && calculation(plan.fromOffset() - 1).equals(base.calculationSha()));
        return base;
    }

    private record Prepared(Data data, Data previous) {}

    /** 基代错误在领取新代前失败。新旧两侧分别核对修订连续性和来源行数。 */
    private Prepared prepare(RedisStandaloneConfiguration config, DatasetBuildPlan plan, DatasetCheckSource source,
                             FeatureRevisions revisions, int expected, Base base) throws Exception {
        if (base == null) {
            var data = DatasetFeaturesJob.aggregate(source.dictionary(), plan.datasetId(), plan.cutoff(), false, null, revisions);
            revisions.verify(expected);
            return new Prepared(data, null);
        }
        var previous = FeatureRevisions.read(ledger, plan, plan.fromOffset() - 1, new StringBuilder());
        var replay = revisions.copy();
        var delta = RatingDelta.inspect(source, previous, revisions, expected);
        var release = FeatureRelease.parse(plan.baseRelease());
        var factory = new LettuceConnectionFactory(config);
        Data old;
        try {
            factory.afterPropertiesSet();
            factory.start();
            var redis = new StringRedisTemplate(factory);
            var publisher = new FeaturePublisher(redis);
            var manifest = redis.opsForValue().get(release.manifest());
            require(manifest != null && hash(manifest).equals(base.manifestSha()));
            old = delta.load(publisher, release);
            publisher.verify(release, plan.datasetId(), plan.cutoff(), old);
            publisher.verifyAbsences(release, previous.absentKeys(old));
            require(Long.valueOf(base.expires()).equals(expiry(redis, release, manifest)));
        } finally {
            factory.destroy();
        }
        var data = delta.rebuild(old, source, plan, replay);
        LoggerFactory.getLogger(FeatureProjection.class).info(
                "增量评分复验范围 offsets=[{},{}) 物品复用={}/{} 用户复用={}/{}",
                plan.fromOffset(), plan.toOffset(), data.items().values().stream().filter(DatasetFeaturesJob.Stats::copied).count(),
                data.items().size(), data.users().values().stream().filter(DatasetFeaturesJob.Stats::copied).count(), data.users().size());
        return new Prepared(data, old);
    }

    private record Sealed(String digest, Long expires) {}

    /** 独占连接的生命周期跟随计算线程，超时返回不能提前释放仍在使用的资源。 */
    private static Sealed materialize(RedisStandaloneConfiguration config, FeatureRelease release,
                                      DatasetBuildPlan plan, Prepared prepared, FeatureRevisions revisions,
                                      RatingParity.Input audit, boolean fresh) throws Exception {
        var factory = new LettuceConnectionFactory(config);
        try {
            factory.afterPropertiesSet();
            factory.start();
            var redis = new StringRedisTemplate(factory);
            var publisher = new FeaturePublisher(redis);
            var data = prepared.data();
            if (fresh && plan.incremental()) {
                publisher.stageDelta(release, plan.datasetId(), plan.cutoff(), data,
                        FeatureRelease.parse(plan.baseRelease()), prepared.previous());
            } else if (fresh) publisher.stage(release, plan.datasetId(), plan.cutoff(), data);
            // 已写完但未确认的代只能读回，不能补写缺片。
            String manifest = redis.opsForValue().get(release.manifest());
            if (manifest == null) return null;
            publisher.verify(release, plan.datasetId(), plan.cutoff(), data);
            publisher.verifyAbsences(release, revisions.absentKeys(data));
            // 全量键值核对通过后，再验证排序路径实际得到的向量。重放同样执行。
            var digest = hash(manifest);
            RatingParity.verify(redis, release, digest, plan.dimensions(), audit);
            Long expires = expiry(redis, release, manifest);
            require(expires != null && expires > 0);
            return new Sealed(digest, expires);
        } finally {
            factory.destroy();
        }
    }

    private static Long expiry(StringRedisTemplate redis, FeatureRelease release, String manifest) {
        return redis.execute(new DefaultRedisScript<>("""
                    if redis.call('GET',KEYS[1]) ~= ARGV[1] then return -1 end
                    return redis.call('EXPIRETIME',KEYS[1])
                    """, Long.class), List.of(release.manifest()), manifest);
    }

    private void authorized(Spec spec) {
        require(Long.valueOf(spec.watermark()).equals(ledger.watermark(spec.scope(), spec.planId())));
    }

    private static String hash(String value) {
        return JobRunService.hash(value.getBytes(StandardCharsets.UTF_8));
    }
}
