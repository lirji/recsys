package com.recsys.ad;

import com.recsys.common.ad.SponsoredAd;
import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.ad.persistence.mapper.addb.AdConversionFactMapper;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import com.recsys.common.constant.RedisKeys;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.recsys.ad.persistence.mapper.addb.AdEventMapper;
import com.recsys.ad.persistence.mapper.sharded.AdCatalogMapper;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 曝光诊断允许丢失。历史反馈须由同一 adDb 事务持久受理，禁止用缓存推断资格。 */
@Component
public class AdEventLogger {

    private static final Logger log = LoggerFactory.getLogger(AdEventLogger.class);
    private static final Duration ATTRIBUTION_TTL = Duration.ofHours(2);

    /** 主库:ad_event(单表 ds_0,不分片)。 */
    private final AdEventMapper events;
    /** 分片库:ad 表(查广告主归因用),按 advertiser_id 分布在 ds_0/ds_1。 */
    private final AdCatalogMapper catalog;
    private final StringRedisTemplate redis;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "ad-event-logger");
        t.setDaemon(true);
        return t;
    });

    private final TransactionTemplate transactions;
    private final AdConversionFactMapper facts;

    /** 事件与独立事实由同一投放库会话提供，事务外才允许刷新缓存。 */
    @Autowired
    public AdEventLogger(@Qualifier("adDbSqlSessionTemplate") SqlSessionTemplate sessions,
                         AdCatalogMapper catalog, StringRedisTemplate redis) {
        this.events = sessions.getMapper(AdEventMapper.class);
        this.catalog = catalog;
        this.redis = redis;
        this.facts = sessions.getMapper(AdConversionFactMapper.class);
        var db = sessions.getConfiguration().getEnvironment().getDataSource();
        transactions = new TransactionTemplate(new JdbcTransactionManager(db));
        transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transactions.setTimeout(6);
    }

    /** 异步记录一次搜索的全部广告曝光。 */
    public void logImpressions(String requestId, String query, long userId, List<SponsoredAd> ads, String adBucket) {
        if (ads == null || ads.isEmpty()) {
            return;
        }
        executor.submit(() -> {
            insertImpressions(requestId, query, userId, ads, adBucket);
            attribute(requestId, ads);
        });
    }

    private void insertImpressions(String requestId, String query, long userId,
                                   List<SponsoredAd> ads, String adBucket) {
        try {
            // 调用方传入本页最终广告；同一INSERT保持原PG JDBC批次的整批失败语义。
            events.insertImpressions(requestId, query, userId, ads, adBucket);
        } catch (Exception e) {
            log.warn("广告曝光落库失败 req={}: {}", requestId, e.getMessage());
        }
    }

    /**
     * 写归因键 ad:expo:{req}:{adId} = "advertiserId;bidwordId;pctrCalib;ecpm;charged;position;bidType"
     * (回查计费上下文:按 bidType 在点击/曝光/转化事件扣 charged)。
     */
    private void attribute(String requestId, List<SponsoredAd> ads) {
        try {
            for (SponsoredAd a : ads) {
                String v = a.advertiserId() + ";" + a.bidwordId() + ";" + a.pctrCalibrated()
                        + ";" + a.ecpm() + ";" + a.chargedPrice() + ";" + a.position()
                        + ";" + (a.bidType() == null ? "CPC" : a.bidType());
                redis.opsForValue().set(RedisKeys.adExposure(requestId, a.adId()), v, ATTRIBUTION_TTL);
            }
        } catch (Exception e) {
            log.debug("写广告归因键失败(忽略) req={}: {}", requestId, e.getMessage());
        }
    }

    /**
     * 回查归因:取该次曝光算好的计费上下文(广告主 + GSP 扣费额 + 计费模式)。
     * Redis 缺失(过期/未开)→ 回退查 ad_event 曝光行 + ad 表(含 optimization_type)。查不到返回 null。
     */
    public ClickAttribution readAttribution(String requestId, long adId) {
        try {
            String v = redis.opsForValue().get(RedisKeys.adExposure(requestId, adId));
            if (v != null) {
                String[] p = v.split(";");
                String bidType = p.length > 6 ? p[6] : "CPC";   // 兼容旧格式(无 bidType 段)
                return new ClickAttribution(Long.parseLong(p[0]), Double.parseDouble(p[4]), bidType);
            }
        } catch (Exception e) {
            log.debug("读广告归因键失败,回退 DB req={} ad={}: {}", requestId, adId, e.getMessage());
        }
        // 分库:ad_event(主库单表)与 ad(分片库)不能跨源 JOIN —— 先主库取计费额,再分片库按 ad_id 取广告主+计费模式。
        try {
            Double charged = events.chargedPrice(requestId, adId);
            if (charged == null) {
                return null;
            }
            var row = catalog.attribution(adId);
            if (row == null || row.advertiserId() == null) return null;
            Long advertiserId = row.advertiserId();
            String bidType = row.bidType();
            return new ClickAttribution(advertiserId, charged, bidType == null ? "CPC" : bidType);
        } catch (Exception e) {
            return null;
        }
    }

    /** 旧诊断写入不参与计费，调用者可以明确获知失败。 */
    public void logFeedback(String requestId, long adId, long userId, String event) {
        if (events.insertFeedback(requestId, adId, userId, event) != 1)
            throw new IllegalStateException("反馈未落库");
    }

    record Receipt(AdEventMapper.Legacy qualification, long cents, boolean fresh) {}

    /** 锁定已核验历史曝光。一次事务提交事件、独立事实和受理凭据，失败不应答成功。 */
    Receipt accept(String requestId, long adId, long userId, boolean conversion, boolean allowed, PacingService pacing) {
        String kind = conversion ? "CONVERSION" : "CLICK";
        var receipt = transactions.execute(tx -> {
            if (!events.legacyReady()) throw new PublicErrorException(ErrorCode.FORBIDDEN);
            var q = events.lockVerified(requestId, adId, userId);
            if (q == null) throw new PublicErrorException(ErrorCode.FORBIDDEN);
            Long prior = events.accepted(q, kind);
            if (prior != null) return new Receipt(q, prior, false);
            if (!allowed) throw new PublicErrorException(ErrorCode.FORBIDDEN);
            Long id = events.feedback(q, kind);
            if (id == null) throw new PublicErrorException(ErrorCode.CONFLICT);
            if (conversion && facts.insert("attributed:" + requestId + ":" + adId,
                    q.advertiserId(), userId, "purchase", 0, java.sql.Timestamp.from(java.time.Instant.now())) != 1) {
                // 既有事实没有对应受理记录，无法确认历史扣款，留待按原号复核。
                throw new PublicErrorException(ErrorCode.CONFLICT);
            }
            long cents = q.charge().equals(conversion ? "CPA" : "CPC") ? q.cents() : 0;
            if (events.accept(q, kind, id, cents) != 1) throw new PublicErrorException(ErrorCode.CONFLICT);
            return new Receipt(q, cents, true);
        });
        // 事务提交后派生模拟缓存。丢失确认、缓存故障均可用原请求重建。
        if (receipt.cents() > 0) {
            var q = receipt.qualification();
            try {
                pacing.project(q.advertiserId(), q.day(), events.projectedCents(q));
            } catch (RuntimeException unavailable) {
                log.warn("旧模拟预算待重建 owner={} day={}",q.advertiserId(),q.day());
            }
        }
        return receipt;
    }

    /** 计费上下文(点击/曝光/转化回查):广告主 + GSP 扣费额 + 计费模式(决定在哪个事件扣)。 */
    public record ClickAttribution(long advertiserId, double chargedPrice, String bidType) {
    }

    @PreDestroy
    void shutdown() {
        executor.shutdown();
    }
}
