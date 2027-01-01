package com.recsys.behavior;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.behavior.events.ControlledBehavior;
import com.recsys.behavior.events.ControlledBehavior.Result;
import com.recsys.common.constant.ActionType;
import com.recsys.common.constant.RedisKeys;
import com.recsys.common.dto.BehaviorEvent;
import com.recsys.common.experiment.BucketTags;
import com.recsys.common.experiment.ExposureAttribution;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import com.recsys.behavior.persistence.mapper.primary.BehaviorMapper;
import com.recsys.behavior.persistence.model.BehaviorWrite;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * 行为落库/投递服务(Track E · E1)。
 *
 * <p>反馈闭环的数据入口:在线埋点 → user_behavior 表(离线 ItemCF/热度/用户向量的输入)。
 *
 * <p>PostgreSQL 是行为写权威；默认保留旧路径，可靠capture与旧best-effort发布互斥:
 * <ul>
 *   <li>capture默认false：先写user_behavior；use-kafka或publish-events开启时至多一次best-effort旧格式发布，不能保证送达。</li>
 *   <li>capture=true：每条源行与不可变Outbox同事务提交；重复CLICK缺事件时按原行修复history义务，独立relay重试发送。</li>
 *   <li>无业务键的重复POST仍可产生多个源行；batch逐条提交，不承诺整批幂等或原子性。</li>
 * </ul>
 *
 * <p>action 一律以大写({@link ActionType#name()})入库,与 I2iRecaller 的
 * {@code action IN ('CLICK','LIKE','PLAY','RATING')} 查询口径对齐。
 */
@Service
public class BehaviorService {

    private static final Logger log = LoggerFactory.getLogger(BehaviorService.class);

    /** 计入点击侧 CTR 分子的正反馈行为(与曝光 IMPRESSION 相对)。 */
    private static final Set<ActionType> CLICK_ACTIONS =
            EnumSet.of(ActionType.CLICK, ActionType.LIKE, ActionType.PLAY);

    // 只操作独立的临时提示键。Redis 时钟统一两端窗口，物品编号始终按十进制字符串传递。
    private static final DefaultRedisScript<Long> REMEMBER_CLICK = new DefaultRedisScript<>("""
            local t = redis.call('TIME')
            local now = t[1] * 1000 + math.floor(t[2] / 1000)
            local ttl = tonumber(ARGV[2])
            redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', now - ttl)
            redis.call('ZREM', KEYS[1], ARGV[1])
            local excess = redis.call('ZCARD', KEYS[1]) - tonumber(ARGV[3])
            if excess >= 0 then redis.call('ZREMRANGEBYRANK', KEYS[1], 0, excess) end
            redis.call('ZADD', KEYS[1], now, ARGV[1])
            return redis.call('PEXPIRE', KEYS[1], ttl)
            """, Long.class);
    private String recentClickScope = "";

    /** 只有与副本引擎配置同一独立范围时才共享短期点击提示。 */
    @Value("${recsys.behavior.recent-click-scope:}")
    public void configureRecentClicks(String scope) {
        if (!scope.isEmpty()) RedisKeys.requireRecentClickScope(scope);
        recentClickScope = scope;
    }

    private final BehaviorMapper behavior;
    private com.recsys.behavior.legacy.LegacyDeliveryInbox deliveryInbox;

    /** 受控部署才允许处理有独立交付权威的曝光号。 */
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    public void configureDelivery(com.recsys.behavior.legacy.LegacyDeliveryInbox inbox) { deliveryInbox=inbox; }

    private com.recsys.behavior.events.BehaviorEventRepository reliableCapture;

    /** 默认兼容模式无此仓储；relay-only不会悄悄开启新写捕获。 */
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    public void configureReliableCapture(com.recsys.behavior.events.BehaviorEventRepository repository,
            com.recsys.behavior.events.BehaviorEventConfiguration.Properties properties) {
        if (properties.captureEnabled()) reliableCapture=repository;
    }
    private final ObjectProvider<KafkaTemplate<String, String>> kafkaProvider;
    private final StringRedisTemplate redis;
    private final MeterRegistry meterRegistry;
    private final ObjectMapper mapper = new ObjectMapper();

    @Value("${recsys.behavior.use-kafka:false}")
    private boolean useKafka;

    /** 本人试点实例与普通行为库分离，禁止旧接口绕过资格核验生成 LIVE 义务。 */
    @Value("${recsys.personal.enabled:false}")
    private boolean personalOnly;

    @Value("${recsys.behavior.topic:behavior-events}")
    private String topic;

    /** P4:use-kafka=false 时，是否在权威入库之外额外把事件发到 behavior-events。 */
    @Value("${recsys.behavior.publish-events:false}")
    private boolean publishEvents;

    /** 数据库Mapper仍使用原主源，Kafka/Redis/指标处理顺序保持。 */
    public BehaviorService(BehaviorMapper behavior,
                           ObjectProvider<KafkaTemplate<String, String>> kafkaProvider,
                           StringRedisTemplate redis,
                           MeterRegistry meterRegistry) {
        this.behavior = behavior;
        this.kafkaProvider = kafkaProvider;
        this.redis = redis;
        this.meterRegistry = meterRegistry;
    }

    /** 新入口不允许退回无幂等保证的写入模式。 */
    boolean controlledAvailable() {
        return !personalOnly && reliableCapture != null;
    }

    /** 受控写只允许可靠捕获，授权由受信调用方提供；未知提交结果须原号重查。 */
    public Result recordControlled(ControlledBehavior.Grant grant, ControlledBehavior request) {
        if (!controlledAvailable()) return Result.REJECTED;
        var receipt = reliableCapture.acceptControlled(grant, request);
        if (receipt.inserted() != null) {
            rememberClick(receipt.inserted());
            recordClickMetric(receipt.inserted());
        }
        return receipt.result();
    }

    /** 接收一条行为事件:点击类行为使用服务端接收时间，并用服务端曝光归因后落地。 */
    public void record(BehaviorEvent raw) {
        if(personalOnly) throw com.recsys.platform.web.PersonalRequests.denied();
        var normalized=normalize(raw);
        // 公开旧入口不得抢占本人资格的唯一键，身份和政策必须走受权回执服务核验。
        if(normalized.exposureId()!=null && normalized.exposureId().startsWith(
                com.recsys.behavior.events.BehaviorEventRepository.PERSONAL_PREFIX)) {
            throw new com.recsys.common.error.PublicErrorException(com.recsys.common.error.ErrorCode.VALIDATION_FAILED);
        }
        BehaviorEvent ev = reserved(normalized.exposureId())?verifiedDelivery(normalized,normalized.exposureId())
                :resolveExposureBucket(normalized);
        if (reliableCapture!=null) {
            var accepted=reliableCapture.accept(ev);
            if (accepted==com.recsys.behavior.events.BehaviorEventRepository.Acceptance.INSERTED) {
                // accept 使用独立事务，返回后源行与发件箱已提交。重复上报不能延长提示窗口。
                rememberClick(ev);
                recordClickMetric(ev);
            } else if (accepted==com.recsys.behavior.events.BehaviorEventRepository.Acceptance.COLLISION) {
                log.warn("行为曝光唯一键归属碰撞 classification=CLICK_OWNER_COLLISION");
            }
            return;
        }
        // DB 是 CLICK 幂等权威；重复曝光 ID updateCount=0，HTTP 仍返回 200，但不重复计数/发事件。
        if (!insert(ev)) {
            log.debug("重复行为已幂等忽略 action={} exposure={}", ev.action(), ev.exposureId());
            return;
        }
        recordClickMetric(ev);
        if (useKafka) {
            KafkaTemplate<String, String> kafka = kafkaProvider.getIfAvailable();
            if (kafka != null) {
                sendKafka(kafka, ev);
                return;
            }
            log.warn("use-kafka=true 但 KafkaTemplate 不可用;事件已入 DB,跳过 Kafka 发布");
        }
        // P4:DB 是 user_behavior 写权威;开 publish-events 时额外把事件发到 behavior-events,
        // 供在线(rec-engine 已看读模型)/离线消费者建各自读模型(双写过渡)。
        if (publishEvents) {
            publishEvent(ev);
        }
    }

    /** 仅为已核验曝光的首次点击填补消费窗口；写失败仍由可靠事件驱动正式投影。 */
    private void rememberClick(BehaviorEvent event) {
        if (recentClickScope.isEmpty() || event.action() != ActionType.CLICK || event.exposureId() == null) return;
        try {
            Long written = redis.execute(REMEMBER_CLICK, List.of(RedisKeys.recentClicks(recentClickScope, event.userId())),
                    Long.toString(event.itemId()), Long.toString(RedisKeys.RECENT_CLICK_TTL_MS),
                    Integer.toString(RedisKeys.RECENT_CLICK_LIMIT));
            if (Long.valueOf(1).equals(written)) return;
        } catch (RuntimeException unavailable) {
            // 已提交的行为不能因临时缓存异常而向客户端返回失败。
        }
        meterRegistry.counter("recsys.behavior.recent_click.failures").increment();
    }

    /** 仅发布事件(已入库,失败不再回插;best-effort)。 */
    private void publishEvent(BehaviorEvent ev) {
        KafkaTemplate<String, String> kafka = kafkaProvider.getIfAvailable();
        if (kafka == null) {
            return;
        }
        try {
            kafka.send(topic, String.valueOf(ev.userId()), mapper.writeValueAsString(ev))
                    .whenComplete((r, e) -> {
                        if (e != null) {
                            log.warn("发布 behavior-events 失败 user={}: {}", ev.userId(), e.getMessage());
                        }
                    });
        } catch (Exception e) {
            log.warn("序列化/发布 behavior-events 失败: {}", e.getMessage());
        }
    }

    /**
     * 在线分桶 CTR 的分子:点击类行为按其曝光分桶打 {@code recsys.click} 计数。
     * 分桶已由 {@link #resolveExposureBucket} 统一补全。Grafana 里
     * {@code recsys.click / recsys.exposure} 即分桶 CTR。
     *
     * <p>bucket 缺失时退化为 na 仍计数,只是归因缺失。
     */
    private void recordClickMetric(BehaviorEvent ev) {
        if (ev.action() == null || !CLICK_ACTIONS.contains(ev.action())) {
            return;
        }
        BucketTags tags = BucketTags.parse(ev.bucket());
        meterRegistry.counter("recsys.click",
                "action", ev.action().name(),
                "recall", tags.recall(), "rank", tags.rank(),
                "rerank", tags.rerank(), "cold", String.valueOf(tags.cold()))
                .increment();
    }

    /**
     * 点击类事件一律回查服务端曝光归因键并把结果写回事件本身。优先按客户端带回的 exposureId
     * 精确校验 user/item；旧客户端缺 ID 时按最近曝光补齐；迁移期最后回退旧 bucket-only 键。
     * 这样 Micrometer、DB、Kafka
     * 三个消费者看到的是同一个 bucket；此前只给指标临时补 bucket、落库仍为 null，会让 ab-report/CUPED
     * 的点击分子无法归因。客户端 bucket 不作为实验臂真值；Redis 不可用或键过期时再校验权威
     * IMPRESSION 行，仍无法验证则清空 exposureId/bucket，不允许伪造归因且不阻塞行为写入。
     */
    private BehaviorEvent resolveExposureBucket(BehaviorEvent ev) {
        if (ev.action() == null || !CLICK_ACTIONS.contains(ev.action())) {
            return ev;
        }
        String bucket = null;
        String exposureId = normalizeExposureId(ev.exposureId());
        boolean exactMismatch = false;
        boolean exactVerified = false;
        try {
            if (exposureId != null) {
                String encoded = redis.opsForValue().get(RedisKeys.exposure(exposureId));
                var attribution = ExposureAttribution.decode(encoded);
                if (attribution.isPresent()) {
                    if (attribution.get().matches(ev.userId(), ev.itemId())) {
                        bucket = attribution.get().bucket();
                        exactVerified = true;
                    } else {
                        // 明确命中但 user/item 不匹配：拒绝伪造/串用这个 ID。
                        exactMismatch = true;
                        exposureId = null;
                    }
                }
            } else {
                String latest = redis.opsForValue().get(RedisKeys.latestExposure(ev.userId(), ev.itemId()));
                String encoded = latest == null ? null : redis.opsForValue().get(RedisKeys.exposure(latest));
                var attribution = ExposureAttribution.decode(encoded);
                if (attribution.isPresent() && attribution.get().matches(ev.userId(), ev.itemId())) {
                    exposureId = latest;
                    bucket = attribution.get().bucket();
                } else {
                    // 滚动升级兼容：老 ExposureLogger 只有 expo:{user}:{item}=bucket。
                    bucket = redis.opsForValue().get(RedisKeys.exposureBucket(ev.userId(), ev.itemId()));
                }
            }
        } catch (Exception e) {
            log.debug("回查曝光归因失败(忽略) user={} item={}: {}", ev.userId(), ev.itemId(), e.getMessage());
        }
        // 老客户端缺少曝光号时可以使用最近提示，但仍须回查同一权威，缓存不能宣告归因成立。
        if(reserved(exposureId)) return verifiedDelivery(ev,exposureId);
        // 客户端 ID 只有经 Redis 或权威 IMPRESSION 行校验后才能进入全局唯一键；固定伪造 ID 不能误伤他人点击。
        if (ev.exposureId() != null && !exactVerified && !exactMismatch) {
            var dbAttribution = findDbAttribution(normalizeExposureId(ev.exposureId()), ev.userId(), ev.itemId());
            if (dbAttribution.isPresent()) {
                exposureId = normalizeExposureId(ev.exposureId());
                bucket = dbAttribution.get().bucket();
            } else {
                exposureId = null;
                bucket = null;
            }
        }
        if (bucket != null && bucket.isBlank()) {
            bucket = null;
        }
        return new BehaviorEvent(ev.userId(), ev.itemId(), ev.action(),
                ev.value(), ev.scene(), bucket, ev.ts(), exposureId);
    }

    private BehaviorEvent normalize(BehaviorEvent ev) {
        // 实验 pre/post 边界必须依赖服务端可信时间；非点击类事件仍保留历史上报时间语义。
        long ts = ev.action() != null && CLICK_ACTIONS.contains(ev.action())
                ? System.currentTimeMillis()
                : (ev.ts() > 0 ? ev.ts() : System.currentTimeMillis());
        return new BehaviorEvent(ev.userId(), ev.itemId(), ev.action(),
                ev.value(), ev.scene(), ev.bucket(), ts, normalizeExposureId(ev.exposureId()));
    }

    private boolean insert(BehaviorEvent ev) {
        // action 存大写枚举名,与召回侧查询口径一致
        int updated = behavior.insert(new BehaviorWrite(ev.userId(), ev.itemId(),
                ev.action() == null ? null : ev.action().name(), ev.value(), ev.scene(),
                ev.bucket(), ev.exposureId(), new Timestamp(ev.ts())));
        return updated > 0;
    }

    private void sendKafka(KafkaTemplate<String, String> kafka, BehaviorEvent ev) {
        try {
            // 按 userId 分区,保证同一用户行为有序
            kafka.send(topic, String.valueOf(ev.userId()), mapper.writeValueAsString(ev))
                    .whenComplete((r, e) -> {
                        if (e != null) {
                            log.warn("Kafka 投递失败(事件已在 DB): {}", e.getMessage());
                        }
                    });
        } catch (Exception e) {
            log.warn("序列化/投递异常(事件已在 DB): {}", e.getMessage());
        }
    }

    private static boolean reserved(String id) {
        return id!=null && id.startsWith(com.recsys.common.behavior.LegacyDelivery.PREFIX);
    }

    /** 快速点击使用投影或权威核对，未知状态由客户端原号重试，禁止清空 ID 后写入第二份行为。 */
    private BehaviorEvent verifiedDelivery(BehaviorEvent event,String id) {
        if(deliveryInbox==null || reliableCapture==null || !CLICK_ACTIONS.contains(event.action())) {
            throw com.recsys.platform.web.PersonalRequests.denied();
        }
        var proof=deliveryInbox.proof(id,event.userId(),event.itemId());
        // 可重建的提示键只使用原有效期，迟到点击不能把过期曝光重新激活。
        long ttl=java.time.Duration.ofHours(2).toMillis();
        long remaining=proof.issuedMs()+ttl-System.currentTimeMillis();
        if(remaining>0 && remaining<=ttl) {
            try {
                redis.opsForValue().set(RedisKeys.exposure(id),
                        new ExposureAttribution(event.userId(),event.itemId(),proof.bucket()).encode(),
                        java.time.Duration.ofMillis(remaining));
            } catch(RuntimeException cacheDown) { meterRegistry.counter("recsys.delivery.hint.failures").increment(); }
        }
        return new BehaviorEvent(event.userId(),event.itemId(),event.action(),event.value(),proof.scene(),proof.bucket(),event.ts(),id);
    }

    private static String normalizeExposureId(String exposureId) {
        if (exposureId == null) {
            return null;
        }
        String normalized = exposureId.trim();
        return normalized.isEmpty() || normalized.length() > 128 ? null : normalized;
    }

    private java.util.Optional<ExposureAttribution> findDbAttribution(
            String exposureId, long userId, long itemId) {
        if (exposureId == null) {
            return java.util.Optional.empty();
        }
        try {
            var rows = behavior.attributedBuckets(exposureId, userId, itemId);
            return rows.isEmpty() ? java.util.Optional.empty()
                    : java.util.Optional.of(new ExposureAttribution(userId, itemId, rows.get(0)));
        } catch (Exception e) {
            log.debug("DB 校验曝光失败(按未验证处理) exposure={}: {}", exposureId, e.getMessage());
            return java.util.Optional.empty();
        }
    }
}
