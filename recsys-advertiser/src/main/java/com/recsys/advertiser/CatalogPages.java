package com.recsys.advertiser;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.advertiser.AdvertiserRepository.AdRow;
import com.recsys.advertiser.authz.AdvertiserAuthz;
import com.recsys.advertiser.catalog.CatalogHttpPolicy;
import com.recsys.advertiser.catalog.CatalogProtocol;
import com.recsys.advertiser.dto.*;
import com.recsys.advertiser.persistence.mapper.primary.AdvertiserMapper;
import com.recsys.advertiser.persistence.mapper.primary.AdvertiserSearchMapper;
import com.recsys.advertiser.persistence.mapper.primary.AdvertiserSearchMapper.Filter;
import com.recsys.common.error.ErrorCode;
import com.recsys.platform.security.ResourceAccess;
import com.recsys.platform.web.PublicHttpException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.MultiValueMap;

import java.time.Duration;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/** 分页前冻结授权范围与有序成员，翻页不再扫描业务全表，不向浏览器暴露分片键和快照内容。 */
@Service
public class CatalogPages {
    private static final int LIMIT = 5000;
    private static final int PAGE = 10;
    private static final int SLOTS = 3;
    private static final Set<String> PARAMS = Set.of("limit", "q", "status", "review", "cursor");

    private final AdvertiserSearchMapper mapper;
    private final AdvertiserMapper ads;
    private final AdvertiserService service;
    private final AdvertiserAuthz authz;
    private final CatalogHttpPolicy policy;
    private final ResourceAccess access;
    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final boolean enabled;

    public CatalogPages(AdvertiserSearchMapper mapper, AdvertiserMapper ads, AdvertiserService service,
                        AdvertiserAuthz authz, CatalogHttpPolicy policy, ResourceAccess access,
                        StringRedisTemplate redis, ObjectMapper json,
                        @Value("${recsys.ad.catalog.pages-enabled:false}") boolean enabled) {
        this.mapper = mapper;
        this.ads = ads;
        this.service = service;
        this.authz = authz;
        this.policy = policy;
        this.access = access;
        this.redis = redis;
        this.json = json;
        this.enabled = enabled;
    }

    public record Page(List<?> items, String nextCursor) {}
    record Member(long id, String revision) {}
    record Snapshot(String filter, List<Member> members, List<String> cursors) {}

    /** 每次都以真实主体重新取授权集合。变化后拒绝旧游标，禁止复用撤权前的详情。 */
    public Page search(Long owner, MultiValueMap<String,String> params) {
        if (!enabled) throw new PublicHttpException(ErrorCode.NOT_FOUND);
        String actor = policy.subject();
        Filter filter = parse(params, owner);
        if (owner != null) authz.requireAdvertiser("view", owner);
        var scope = owner == null ? authz.catalogOwners(LIMIT) : List.of(owner);
        if (scope.isEmpty()) {
            if (params.containsKey("cursor")) throw conflict();
            return new Page(List.of(), null);
        }
        try {
            String key = "recsys:catalog:page:" + digest(List.of(access.scope(), actor)) + ":";
            String fingerprint = digest(List.of(owner == null ? "advertisers" : "ads", filter, scope));
            String cursor = params.getFirst("cursor");
            Snapshot snapshot;
            List<?> rows;
            int offset;
            if (cursor == null) {
                var all = select(owner, owner == null ? scope : null, filter);
                var members = members(all);
                var tokens = IntStream.range(1, (all.size() + PAGE - 1) / PAGE)
                        .mapToObj(n -> UUID.randomUUID().toString()).toList();
                snapshot = new Snapshot(fingerprint, members, tokens);
                rows = all.subList(0, Math.min(PAGE, all.size()));
                offset = 0;
                if (!tokens.isEmpty()) save(key, snapshot);
            } else {
                snapshot = load(key, cursor, fingerprint);
                offset = snapshot.cursors.indexOf(cursor) + 1;
                var expected = snapshot.members.subList(offset * PAGE, Math.min((offset + 1) * PAGE, snapshot.members.size()));
                rows = select(owner, expected.stream().map(Member::id).toList(), filter);
                if (!members(rows).equals(expected)) throw conflict();
            }
            String next = offset < snapshot.cursors.size() ? snapshot.cursors.get(offset) : null;
            if (owner == null) {
                var visible = rows.stream().map(AdvertiserView.class::cast).toList();
                if (!scope.containsAll(visible.stream().map(AdvertiserView::advertiserId).toList())
                        || authz.filterViewable(visible, AdvertiserView::advertiserId).size() != visible.size()) throw conflict();
                return new Page(visible.stream().map(service::enrichBudget).toList(), next);
            }
            authz.requireAdvertiser("view", owner);
            return new Page(assemble(rows.stream().map(AdRow.class::cast).toList()), next);
        } catch (JsonProcessingException | DataAccessException failed) {
            throw new PublicHttpException(ErrorCode.SERVICE_UNAVAILABLE);
        }
    }

    private List<?> select(Long owner, List<Long> ids, Filter filter) {
        if (owner != null) {
            if (ads.countAdvertiser(owner) != 1) throw new PublicHttpException(ErrorCode.NOT_FOUND);
            var rows = mapper.ads(owner, ids, filter);
            if (rows.stream().anyMatch(row -> row.advertiserId() != owner)) throw conflict();
            return rows;
        }
        List<AdvertiserView> result = new ArrayList<>();
        for (int shard = 0; shard < 2; shard++) {
            int index = shard;
            var part = ids.stream().filter(id -> id % 2 == index).toList();
            if (!part.isEmpty()) result.addAll(mapper.advertisers(part, filter));
        }
        result.sort(Comparator.comparingLong(AdvertiserView::advertiserId));
        return result;
    }

    private List<Member> members(List<?> rows) throws JsonProcessingException {
        if (rows.size() > LIMIT) throw new PublicHttpException(ErrorCode.CATALOG_SNAPSHOT_LIMIT);
        var result = new ArrayList<Member>();
        for (var row : rows) {
            long id = row instanceof AdvertiserView advertiser ? advertiser.advertiserId() : ((AdRow)row).adId();
            if (id <= 0 || !result.isEmpty() && result.getLast().id() >= id) throw conflict();
            result.add(new Member(id, digest(row)));
        }
        return result;
    }

    private String digest(Object data) throws JsonProcessingException {
        return CatalogProtocol.sha256(json.writeValueAsBytes(data));
    }

    /** 单主体限三份快照，Redis 原子占槽，五分钟后释放。游标可重读而不延长保留时间。 */
    private void save(String key, Snapshot snapshot) throws JsonProcessingException {
        String value = json.writeValueAsString(snapshot);
        for (int i = 0; i < SLOTS; i++) {
            if (Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(key+i, value, Duration.ofMinutes(5)))) return;
        }
        throw new PublicHttpException(ErrorCode.TOO_MANY_REQUESTS);
    }

    private Snapshot load(String key, String token, String filter) throws JsonProcessingException {
        for (int i = 0; i < SLOTS; i++) {
            String raw = redis.opsForValue().get(key+i);
            if (raw == null) continue;
            Snapshot snapshot = json.readValue(raw, Snapshot.class);
            if (snapshot.filter.equals(filter) && snapshot.cursors.contains(token)) return snapshot;
        }
        throw conflict();
    }

    /** 只对当页广告批量查询独立的词、创意和向量表。 */
    private List<AdView> assemble(List<AdRow> rows) {
        if (rows.isEmpty()) return List.of();
        var ids = rows.stream().map(AdRow::adId).toList();
        var words = mapper.words(ids);
        var creatives = mapper.creatives(ids);
        if (words.size() > 10240 || creatives.size() > 10240) throw new PublicHttpException(ErrorCode.CATALOG_SNAPSHOT_LIMIT);
        var bids = words.stream().collect(Collectors.groupingBy(BidwordView::adId));
        var assets = creatives.stream().collect(Collectors.groupingBy(CreativeView::adId));
        var embedded = Set.copyOf(ads.embeddingAdIds(ids.toArray(Long[]::new)));
        return rows.stream().map(r -> new AdView(r.adId(), r.advertiserId(), r.itemId(), r.title(), r.landingUrl(),
                r.qualityScore(), r.status(), r.optimizationType(), r.targetCpa(), r.audienceId(),
                embedded.contains(r.adId()), bids.getOrDefault(r.adId(), List.of()), assets.getOrDefault(r.adId(), List.of()),
                r.reviewStatus(), r.reviewReason())).toList();
    }

    static Filter parse(MultiValueMap<String,String> params, Long owner) {
        String q = params.getFirst("q"), status = params.getFirst("status"), review = params.getFirst("review");
        String cursor = params.getFirst("cursor");
        if (!PARAMS.containsAll(params.keySet()) || params.values().stream().anyMatch(p -> p.size()!=1)
                || !"10".equals(params.getFirst("limit")) || q != null && (q.length() > 1024 || q.chars().anyMatch(Character::isISOControl))
                || status != null && !Set.of("active", "paused").contains(status)
                || review != null && (owner == null || !Set.of("approved","pending_review","rejected","unknown").contains(review))
                || cursor != null && (cursor.isBlank() || cursor.length() > 512)) {
            throw new PublicHttpException(ErrorCode.BAD_REQUEST);
        }
        Long id = null;
        if (q != null && q.matches("[1-9][0-9]{0,18}")) {
            try { id = Long.valueOf(q); } catch (NumberFormatException overflow) { /* 仍允许按名称匹配。 */ }
        }
        return new Filter(q == null || q.isEmpty() ? null : q, id, status, review);
    }

    private static PublicHttpException conflict() {
        return new PublicHttpException(ErrorCode.CONFLICT);
    }
}
