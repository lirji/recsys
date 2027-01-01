package com.recsys.offline;

import com.recsys.common.constant.ActionType;
import com.recsys.common.constant.FeatureRelease;
import com.recsys.common.constant.FeedbackPolicy;
import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.persistence.mapper.dataset.DatasetMapper;
import com.recsys.persistence.spring.SpringSqlSessions;
import org.mybatis.spring.SqlSessionTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/** 仅在显式指定的独立训练库与隔离 Redis 之间构建评分特征，旧 build-features 不变。 */
public final class DatasetFeaturesJob implements OfflineJob {
    static final String NAME = "dataset-features";
    private static final Logger LOG = LoggerFactory.getLogger(DatasetFeaturesJob.class);
    private final DatasetMapper mapper;
    private final RedisStandaloneConfiguration config;

    /** 读取账号只需两个已发布视图的 SELECT 权限。不使用主库和线上 Redis 的默认地址。 */
    public DatasetFeaturesJob(@Value("${DATASET_JDBC_URL:}") String url,
                              @Value("${DATASET_DB_USER:}") String user,
                              @Value("${DATASET_DB_PASSWORD:}") String password,
                              @Value("${DATASET_REDIS_HOST:}") String host,
                              @Value("${DATASET_REDIS_PORT:0}") int port,
                              @Value("${DATASET_REDIS_PASSWORD:}") String redisPassword) throws Exception {
        if (!url.startsWith("jdbc:postgresql://") || user.isBlank() || password.isBlank()
                || host.isBlank() || port < 1 || port > 65535) {
            throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
        }
        var source = new DriverManagerDataSource(url, user, password);
        mapper = new SqlSessionTemplate(SpringSqlSessions.create(source,
                "classpath*:mapper/offline/dataset/*.xml")).getMapper(DatasetMapper.class);
        config = new RedisStandaloneConfiguration(host, port);
        if (!redisPassword.isEmpty()) config.setPassword(redisPassword);
    }

    @Override
    public String name() { return NAME; }

    /** 数据版本、时间上界与被替换的版本都是显式参数。首次发布用 none。 */
    @Override
    public void run(ApplicationArguments args) throws Exception {
        execute(args);
    }

    /** 返回实际版本供后续对照。封存、对照和正式发布的参数互斥。 */
    FeatureRelease execute(ApplicationArguments args) throws Exception {
        String id = JobArguments.text(args, "dataset-id", "");
        String scope = JobArguments.text(args, "scope", "");
        String expected = JobArguments.text(args, "expected-release", "");
        boolean verify = args.containsOption("verify-release");
        boolean stage = args.containsOption("stage-only");
        if (stage) {
            if (!JobArguments.bool(args, "stage-only", false) || verify || !expected.isEmpty()) {
                throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
            }
            expected = "none";
        }
        if (verify) {
            if (!expected.isEmpty()) throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
            expected = JobArguments.text(args, "verify-release", "");
            if (expected.equals("none")) throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
        }
        long cutoff = DatasetPreflightJob.cutoff(args);
        if (!id.matches("[a-f0-9]{64}") || !scope.matches("[a-zA-Z0-9_-]{1,48}")
                || !(expected.equals("none") || expected.startsWith(scope + ":"))) {
            throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
        }
        if (!expected.equals("none")) FeatureRelease.parse(expected);
        boolean expanded = switch (JobArguments.text(args, "indexes", "base")) {
            case "base" -> false;
            case "cf-idf" -> true;
            default -> throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
        };
        FrozenFeedback.Model model = null;
        if (args.containsOption("observations") || args.containsOption("observations-sha256")) {
            if (!expanded) throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
            model = FrozenFeedback.read(args).bandit(scope, id, cutoff);
        }
        var data = aggregate(mapper, id, cutoff, expanded, model);
        var factory = new LettuceConnectionFactory(config);
        try {
            factory.afterPropertiesSet();
            factory.start();
            var redis = new StringRedisTemplate(factory);
            var publisher = new FeaturePublisher(redis);
            if (stage) {
                var staged = publisher.stage(scope, id, cutoff, data);
                LOG.info("训练特征已封存，版本={} 来源={} 截点={} 评分={} 用户={} 物品={} 热榜={}",
                        staged.id(), id, cutoff, data.rows(), data.users().size(), data.items().size(), data.hot().size());
                return staged;
            }
            var release = verify ? FeatureRelease.parse(expected) : new FeatureRelease(scope, UUID.randomUUID());
            LOG.info("准备训练特征版本={} 来源={} 截点={}", release.id(), id, cutoff);
            if (verify) {
                publisher.verify(release, id, cutoff, data);
                LOG.info("训练特征核对通过，版本={} 评分={} 用户={} 物品={} 热榜={}",
                        release.id(), data.rows(), data.users().size(), data.items().size(), data.hot().size());
                return release;
            }
            publisher.publish(release, expected, id, cutoff, data);
            LOG.info("训练特征发布成功，版本={} 评分={} 用户={} 物品={} 热榜={}",
                    release.id(), data.rows(), data.users().size(), data.items().size(), data.hot().size());
            return release;
        } finally {
            factory.destroy();
        }
    }

    record Data(int rows, Map<Long, Stats> items, Map<Long, Stats> users, Map<Long, Double> hot,
                DatasetIndexes indexes, FrozenFeedback.Model bandit) {
        Data(int rows, Map<Long, Stats> items, Map<Long, Stats> users, Map<Long, Double> hot) {
            this(rows, items, users, hot, null, null);
        }
    }

    /** 所有评分进入统计，只有 v2 兴趣事件进入热榜。只读不可变数据，游标按原文件行号推进。 */
    static Data aggregate(DatasetMapper mapper, String id, long cutoff, boolean expanded,
                          FrozenFeedback.Model bandit) {
        return aggregate(mapper, id, cutoff, expanded, bandit, new FeatureRevisions());
    }

    /** 删除和订正先于所有统计计算，避免已删除的贡献留在另一实体、分母或热榜中。 */
    static Data aggregate(DatasetMapper mapper, String id, long cutoff, boolean expanded,
                          FrozenFeedback.Model bandit, FeatureRevisions revisions) {
        var positives = new TreeMap<Long, java.util.List<DatasetMapper.Sample>>();
        var items = new TreeMap<Long, Stats>();
        var users = new TreeMap<Long, Stats>();
        var hot = new TreeMap<Long, Double>();
        int after = 0;
        int count = 0;
        while (true) {
            var rows = mapper.samples(id, cutoff, after, 2000);
            if (rows.isEmpty()) break;
            for (var original : rows) {
                // 截点过滤允许行号跳跃。重复消费同一个游标会放大计数，不能按用户和物品去重。
                if (original.rowNo() <= after || original.eventSeconds() > cutoff) {
                    throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID);
                }
                // 即使整页都被删除，源游标也必须越过这一页。
                after = original.rowNo();
                var row = revisions.apply(original);
                if (row == null) continue;
                items.computeIfAbsent(row.itemId(), k -> new Stats()).add(row.rating());
                var user = users.computeIfAbsent(row.userId(), k -> new Stats());
                user.addUser(row);
                double weight = FeedbackPolicy.interestWeight(ActionType.RATING, row.rating());
                if (weight > 0) {
                    hot.merge(row.itemId(), weight, Double::sum);
                    if (expanded) positives.computeIfAbsent(row.userId(), k -> new java.util.ArrayList<>()).add(row);
                }
                count++;
            }
        }
        if (hot.isEmpty()) throw new PublicErrorException(ErrorCode.JOB_NO_BEHAVIOR);
        return new Data(count, items, users, hot, expanded ? DatasetIndexes.build(positives, mapper, id) : null, bandit);
    }

    /** 与旧 build-features 的字段名、总体标准差和四位舍入保持一致。 */
    static final class Stats {
        private int count;
        private Map<String, String> frozen;

        /** 基代只能按原字段复用，无法从四位小数反推原始统计。 */
        static Stats frozen(int count, Map<String, String> fields) {
            var stats = new Stats();
            stats.count = count;
            stats.frozen = new TreeMap<>(fields);
            return stats;
        }

        boolean copied() { return frozen != null; }

        void addUser(DatasetMapper.Sample row) {
            add(row.rating());
            categories.computeIfAbsent(row.category(), k -> new Stats()).add(row.rating());
        }
        private double sum;
        private double squares;
        private final Map<String, Stats> categories = new TreeMap<>();

        void add(double rating) {
            if (copied()) throw new IllegalStateException("已封存特征不可继续聚合");
            count++;
            sum += rating;
            squares += rating * rating;
        }

        int count() { return count; }

        Map<String, String> features(int maximum, boolean item) {
            if (copied()) return frozen;
            var fields = new TreeMap<String, String>();
            double logMax = Math.log1p(maximum);
            double avg = sum / count;
            fields.put(item ? "item_pop_norm" : "user_act_norm", round(Math.log1p(count) / logMax));
            fields.put(item ? "item_avg_rating" : "user_avg_rating", round(avg));
            if (item) {
                fields.put("item_rating_cnt", round(count));
                fields.put("item_rating_std", round(Math.sqrt(Math.max(0, squares / count - avg * avg))));
            }
            categories.forEach((category, stats) -> {
                fields.put("catavg:" + category, round(stats.sum / stats.count));
                fields.put("catcnt_norm:" + category, round(Math.log1p(stats.count) / logMax));
                fields.put("catratio:" + category, round((double) stats.count / count));
            });
            return fields;
        }

        private static String round(double value) {
            return Double.toString(Math.round(value * 10000.0) / 10000.0);
        }
    }
}
