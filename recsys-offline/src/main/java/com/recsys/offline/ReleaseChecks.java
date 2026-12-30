package com.recsys.offline;

import com.recsys.common.constant.FeatureRelease;
import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.common.recall.RecallChannel;
import com.recsys.common.recall.ServingSnapshot;
import com.recsys.offline.ReleaseQuality.Count;
import com.recsys.offline.ReleaseQuality.Evidence;
import com.recsys.offline.persistence.mapper.dataset.DatasetMapper;
import com.recsys.offline.persistence.mapper.dataset.ReleaseCoverageMapper;
import com.recsys.offline.persistence.mapper.dataset.ReleaseCoverageMapper.Dataset;
import com.recsys.persistence.spring.SpringSqlSessions;
import org.slf4j.LoggerFactory;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static com.recsys.offline.ReleaseAuditPlan.require;

/** 仅从显式训练数据源、隔离 Redis 与按摘要锁定的实例统计读取聚合事实。 */
final class ReleaseChecks {
    private final ReleaseAuditPlan plan;
    private final Path directory;
    private final Environment env;
    private final DatasetMapper data;
    private final ReleaseCoverageMapper coverage;

    ReleaseChecks(ReleaseAuditPlan plan, Path directory, Environment env) throws Exception {
        this.plan = plan;
        this.directory = directory;
        this.env = env;
        var url = setting("DATASET_JDBC_URL");
        require(url.startsWith("jdbc:postgresql://"));
        var db = new DriverManagerDataSource(url,setting("DATASET_DB_USER"),setting("DATASET_DB_PASSWORD"));
        var sessions = SpringSqlSessions.postgres(SpringSqlSessions.create(db,"classpath*:mapper/offline/dataset/*.xml"));
        this.data = sessions.getMapper(DatasetMapper.class);
        this.coverage = sessions.getMapper(ReleaseCoverageMapper.class);
    }

    private String setting(String key) {
        var value = env.getProperty(key,"");
        require(!value.isBlank());
        return value;
    }

    Evidence read(String source,long now) throws InterruptedException {
        var counts = new HashMap<String,Count>();
        long until = now + ReleaseQuality.TTL;
        try {
            if ("RUNTIME".equals(source)) return runtime(now);
            var ds = coverage.dataset(plan.datasetId(),plan.cutoff());
            if (ds == null) return new Evidence(source,now,until,true,Map.of());
            switch (source) {
                case "DATASET" -> {
                    counts.put("MOVIES/ALL",new Count(ds.movies(),ds.expectedMovies()));
                    counts.put("RATINGS/ALL",new Count(ds.ratings(),ds.expectedRatings()));
                }
                case "VECTORS" -> {
                    var v = coverage.vectors(plan.datasetId(),plan.cutoff(),plan.scope(),plan.vectorVersion());
                    if (v != null) {
                        counts.put("ITEM_INDEX/VECTOR",new Count(v.items(),ds.movies()));
                        counts.put("USER_INDEX/VECTOR",new Count(v.users(),ds.positiveUsers()));
                    }
                }
                case "RECALL" -> {
                    var r = coverage.recall(plan.datasetId(),plan.scope(),plan.recallVersion());
                    if (r != null) {
                        counts.put("ITEM_INDEX/TWO_TOWER",new Count(r.tower(),ds.movies()));
                        counts.put("ITEM_INDEX/MULTI_INTEREST",new Count(r.mind(),ds.movies()));
                        counts.put("ITEM_INDEX/GRAPH",new Count(r.graphItems(),ds.movies()));
                        counts.put("USER_INDEX/GRAPH",new Count(r.graphUsers(),ds.users()));
                        counts.put("ITEM_INDEX/TIGER",new Count(r.codes(),ds.movies()));
                    }
                }
                case "FEATURES" -> until = Math.min(until,features(counts,ds,now));
                default -> throw new IllegalArgumentException();
            }
            return new Evidence(source,now,until,true,counts);
        } catch (Exception failure) {
            if (failure instanceof InterruptedException || Thread.currentThread().isInterrupted()) throw new InterruptedException();
            // 一个可选源不可达不能掩盖其他结论，也不能当作合格的空样本。
            LoggerFactory.getLogger(ReleaseChecks.class).warn("巡检来源无法核实 source={} failure={}",
                    source,failure.getClass().getSimpleName());
            return new Evidence(source,now,until,false,Map.of());
        }
    }

    private long features(Map<String,Count> counts, Dataset ds, long now) throws Exception {
        int port = Integer.parseInt(setting("DATASET_REDIS_PORT"));
        require(port>0 && port<=65535);
        var config = new RedisStandaloneConfiguration(setting("DATASET_REDIS_HOST"),port);
        String password = env.getProperty("DATASET_REDIS_PASSWORD","");
        if (!password.isEmpty()) config.setPassword(password);
        var factory = new LettuceConnectionFactory(config);
        try {
            factory.afterPropertiesSet();
            factory.start();
            var redis = new StringRedisTemplate(factory);
            var release = FeatureRelease.parse(plan.featureRelease());
            String manifest = redis.opsForValue().get(release.manifest());
            boolean matches = FeatureRelease.validManifest(manifest)
                    && JobRunService.hash(manifest.getBytes(StandardCharsets.UTF_8)).equals(plan.featureSha())
                    && manifest.contains("|" + plan.datasetId() + "|" + plan.cutoff() + "|");
            counts.put("VERSION_MATCH/ALL",new Count(matches ? 1 : 0,1));
            if (!matches) return now + ReleaseQuality.TTL;
            long remaining = redis.getExpire(release.manifest());
            long age = FeaturePublisher.MANIFEST_TTL - remaining;
            require(remaining>0 && age>=0);
            counts.put("AGE_SECONDS/ALL",new Count(age,1));
            FrozenFeedback.Model model = null;
            if (!"none".equals(plan.observationsSha())) {
                String file = directory.resolve(plan.observationsSha()+".json").toString();
                model = FrozenFeedback.read(new DefaultApplicationArguments("--observations="+file,
                        "--observations-sha256="+plan.observationsSha())).bandit(plan.scope(),plan.datasetId(),plan.cutoff());
            }
            var expected = DatasetFeaturesJob.aggregate(data,plan.datasetId(),plan.cutoff(),!manifest.startsWith("v2|"),model);
            try {
                new FeaturePublisher(redis).verify(release,plan.datasetId(),plan.cutoff(),expected);
                require(manifest.equals(redis.opsForValue().get(release.manifest())));
            } catch (PublicErrorException mismatch) {
                if (mismatch.errorCode()!=ErrorCode.JOB_STATUS_INVALID) throw mismatch;
                counts.put("PARITY/ALL",new Count(0,1));
                return now+remaining;
            }
            // 逐字段复算成功后才允许以来源非空的实体计入覆盖，合法零值不会被当作缺失。
            if (plan.schemaVersion()==2) {
                var result=FeatureParityJob.verify(directory,plan);
                counts.put("PARITY/ALL",new Count(result.passed()?1:0,1));
            } else counts.put("PARITY/ALL",new Count(1,1));
            counts.put("ITEM_NONDEFAULT/ALL",new Count(expected.items().size(),ds.movies()));
            counts.put("USER_NONDEFAULT/ALL",new Count(expected.users().size(),ds.users()));
            var idx = expected.indexes();
            if (idx!=null) {
                counts.put("COVERAGE/I2I",new Count(idx.itemCf().size(),ds.movies()));
                counts.put("COVERAGE/U2U",new Count(idx.userCf().size(),ds.users()));
                counts.put("COVERAGE/SWING",new Count(idx.swing().size(),ds.movies()));
                counts.put("COVERAGE/LEXICAL",new Count(idx.idf().totalDocuments(),ds.movies()));
            }
            return now+remaining;
        } finally { factory.destroy(); }
    }

    private Evidence runtime(long now) throws Exception {
        if ("none".equals(plan.runtimeSha())) return new Evidence("RUNTIME",now,now+ReleaseQuality.TTL,true,Map.of());
        var snapshot = ReleaseAuditPlan.JSON.readValue(ReleaseAuditPlan.bytes(directory,plan.runtimeSha()),ServingSnapshot.class);
        require(snapshot.schemaVersion()==1 && plan.scope().equals(snapshot.scope())
                && snapshot.instance().matches("[a-zA-Z0-9._-]{1,96}")
                && plan.featureRelease().equals(snapshot.featureRelease()) && plan.rankSha().equals(snapshot.rankSha())
                && snapshot.from()>0 && snapshot.from()<=snapshot.observedAt() && snapshot.observedAt()<=plan.businessWindow()
                && snapshot.observedAt()-snapshot.from()<=360 && snapshot.members()>=snapshot.ready() && snapshot.ready()>=0
                && snapshot.fallback()>=0 && snapshot.adopted()>=0 && snapshot.requested()>=0
                && Math.addExact(snapshot.adopted(),snapshot.fallback())==snapshot.requested());
        var c = new HashMap<String,Count>();
        c.put("MEMBER_MATCH/ONNX",new Count(snapshot.ready(),snapshot.members()));
        c.put("ADOPTION/ONNX",new Count(snapshot.adopted(),snapshot.requested()));
        c.put("FALLBACK/ONNX",new Count(snapshot.fallback(),snapshot.requested()));
        snapshot.lanes().forEach((name,lane) -> {
            RecallChannel.valueOf(name);
            require(lane.requested()>=lane.onTime() && lane.onTime()>=0 && lane.returned()>=lane.unique()
                    && lane.unique()>=0 && (lane.returned()==0 || lane.onTime()>0));
            c.put("ON_TIME/"+name,new Count(lane.onTime(),lane.requested()));
            c.put("UNIQUE_SHARE/"+name,new Count(lane.unique(),lane.returned()));
        });
        return new Evidence("RUNTIME",snapshot.observedAt(),snapshot.observedAt()+ReleaseQuality.TTL,true,c);
    }
}
