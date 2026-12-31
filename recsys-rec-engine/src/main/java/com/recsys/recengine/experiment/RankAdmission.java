package com.recsys.recengine.experiment;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.common.constant.FeatureRelease;
import com.recsys.common.constant.RedisKeys;
import com.recsys.common.feature.FeatureService;
import com.recsys.content.ContentService;
import com.recsys.rank.OnnxRankService;
import com.recsys.rank.RankComparison;
import com.recsys.rank.RankProperties;
import com.recsys.rank.RuleRankService;
import com.recsys.recengine.persistence.mapper.primary.ExperimentVersionMapper.RankProof;
import com.recsys.recall.PublishedVectorIndex;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/** 复用实验心跳做单实例打分。探针只读特征和目录，不经过在线分桶、曝光、混排和采集。 */
@Component
@ConditionalOnProperty(prefix="recsys.experiment.versions", name={"enabled","model-admission"}, havingValue="true")
public final class RankAdmission {
    enum State {
        READY("READY"), ABSENT("ABSENT"), INVALID("INVALID"), WARMING("WARMING");
        final String code;
        State(String code) { this.code = code; }
    }
    record Expected(long item, double score) {}
    record Sample(int schemaVersion, String scope, String dataset, String release, String featureDigest,
                  String artifact, String manifest, String probeRef, long user, List<Expected> expected) {}
    record Observation(State state, RankProof proof, long at) {}
    private static final ObjectMapper JSON = new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT);
    private static final RankProof EMPTY = new RankProof(null, null);
    private final ObjectProvider<OnnxRankService> models;
    private final RankProperties properties;
    private final RuleRankService rule;
    private final ContentService content;
    private final FeatureService features;
    private final StringRedisTemplate redis;
    private final String path, pin, selected, vector;
    private volatile Observation last = new Observation(State.WARMING, EMPTY, 0);

    public RankAdmission(ObjectProvider<OnnxRankService> models, RankProperties properties, RuleRankService rule,
                         ContentService content, FeatureService features, StringRedisTemplate redis,
                         Optional<PublishedVectorIndex> index,
                         @Value("${recsys.rank.probe-file}") String path,
                         @Value("${recsys.rank.probe-sha256}") String pin,
                         @Value("${recsys.feature.release}") String selected) {
        this.models = models;
        this.properties = properties;
        this.rule = rule;
        this.content = content;
        this.features = features;
        this.redis = redis;
        this.path = path;
        this.pin = pin;
        this.selected = selected;
        this.vector = index.map(i -> i.revision().version()).orElse("none");
    }

    /** 非必需模型异常不能妨碍 v1 接流，但不能为新实验提供证明。 */
    Observation inspect(String scope) {
        try {
            var service = models.getIfAvailable();
            if (service == null) return track(State.ABSENT, EMPTY);
            var identity = service.identity();
            if (identity == null) return track(State.INVALID, EMPTY);
            var sample = read();
            var release = FeatureRelease.parse(selected);
            String manifest = redis.opsForValue().get(release.manifest());
            if (!scope.equals(release.scope()) || !scope.equals(sample.scope) || !scope.equals(identity.scope())
                    || !selected.equals(sample.release) || !FeatureRelease.validManifest(manifest)
                    || !manifest.split("[|]")[1].equals(sample.dataset) || !VersionPayload.digest(manifest).equals(sample.featureDigest)
                    || !identity.dataset().equals(sample.dataset) || !"dense-v5".equals(identity.feature())
                    || !vector.equals(identity.vector()) || !identity.artifact().equals(sample.artifact)
                    || !identity.manifest().equals(sample.manifest) || !identity.probe().equals(sample.probeRef)) {
                return track(State.INVALID, EMPTY);
            }
            // 探针只用固定候选打分，无法发现同代热门榜丢失。心跳只查数量和有效期，不扫描榜单。
            String hot = release.prefix() + RedisKeys.HOT_RECALL;
            long expectedHot = Long.parseLong(manifest.split("[|]")[6]);
            if (!Long.valueOf(expectedHot).equals(redis.opsForZSet().size(hot))
                    || !coversManifest(hot, release.manifest())) {
                return track(State.INVALID, EMPTY);
            }
            var ids = sample.expected.stream().map(Expected::item).toList();
            var actual = RankComparison.compare(sample.user, ids, features, content, rule, service);
            if (!actual.comparable() || !"onnx".equals(actual.served()) || !"ok".equals(actual.reason())
                    || !sample.artifact.equals(actual.artifact()) || actual.rows().size() != ids.size()) {
                return track(State.INVALID, EMPTY);
            }
            var scores = new HashMap<Long, Double>();
            for (var row : actual.rows()) scores.put(row.itemId(), row.modelScore());
            for (var expected : sample.expected) {
                Double value = scores.get(expected.item);
                if (value == null || !Double.isFinite(value) || Math.abs(value - expected.score) > 1e-5) {
                    return track(State.INVALID, EMPTY);
                }
            }
            return track(State.READY, new RankProof(pin, identity.artifact()));
        } catch (Exception | LinkageError e) {
            return track(State.INVALID, EMPTY);
        }
    }

    /** 封存时数据键须覆盖清单寿命。先读热榜，避免将两次查询的间隔误算为数据提前失效。 */
    private boolean coversManifest(String hot, String manifest) {
        Long remaining = redis.getExpire(hot, TimeUnit.SECONDS);
        Long required = redis.getExpire(manifest, TimeUnit.SECONDS);
        return required != null && required > 0 && remaining != null && remaining >= required;
    }

    private Sample read() throws Exception {
        var file = Path.of(path);
        if (!file.isAbsolute() || !file.normalize().equals(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("探针文件不合法");
        }
        byte[] bytes;
        try (var in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) { bytes = in.readNBytes(32769); }
        if (bytes.length > 32768 || !HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)).equals(pin)) {
            throw new IllegalArgumentException("探针文件摘要不符");
        }
        var sample = JSON.readValue(bytes, Sample.class);
        if (sample.schemaVersion != 1 || sample.user <= 0 || sample.expected.size() < 2 || sample.expected.size() > 32
                || sample.expected.stream().anyMatch(e -> e.item <= 0 || !Double.isFinite(e.score) || e.score < 0 || e.score > 1)
                || sample.expected.stream().map(Expected::item).distinct().count() != sample.expected.size()
                || sample.expected.stream().mapToDouble(Expected::score).max().orElseThrow()
                - sample.expected.stream().mapToDouble(Expected::score).min().orElseThrow() <= 2e-5) {
            throw new IllegalArgumentException("探针输入或独立参考分无效");
        }
        return sample;
    }

    private Observation track(State state, RankProof proof) {
        last = new Observation(state, proof, System.nanoTime());
        return last;
    }

    boolean required(VersionPayload candidate) { return candidate.usesOnnx(properties.getStrategy()); }

    /** 模型必需时，长时间无任何新探针也不应保持健康。 */
    public String status() {
        var current = last;
        if (current.state == State.READY && System.nanoTime() - current.at > TimeUnit.SECONDS.toNanos(15)) return "STALE";
        return current.state.code;
    }

    RankProof current() { return "READY".equals(status()) ? last.proof : null; }
}
