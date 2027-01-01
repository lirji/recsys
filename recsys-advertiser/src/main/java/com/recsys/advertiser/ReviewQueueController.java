package com.recsys.advertiser;

import com.recsys.advertiser.authz.AdvertiserAuthz;
import com.recsys.advertiser.catalog.CatalogHttpPolicy;
import com.recsys.advertiser.catalog.CatalogProperties;
import com.recsys.advertiser.catalog.CatalogJson;
import com.recsys.advertiser.catalog.CatalogFragments;
import com.recsys.advertiser.persistence.mapper.primary.CatalogBusinessMapper;
import com.recsys.advertiser.persistence.mapper.primary.CatalogBusinessMapper.Review;
import com.recsys.common.error.ErrorCode;
import com.recsys.platform.web.PublicHttpException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import java.time.Instant;
import java.util.*;

/** 仅返回当前可见且已物化的广告版本。变更时间指目录更新时间，不冒充审核时间。 */
@RestController
@ConditionalOnProperty(name="recsys.ad.catalog.reviews-enabled",havingValue="true")
public class ReviewQueueController {
    private final CatalogBusinessMapper mapper;
    private final CatalogHttpPolicy policy;
    private final AdvertiserAuthz authz;

    private final CatalogJson json;
    private final UUID source;

    public ReviewQueueController(CatalogBusinessMapper mapper,CatalogHttpPolicy policy,AdvertiserAuthz authz,
                                 CatalogProperties properties,com.fasterxml.jackson.databind.ObjectMapper objectMapper) {
        this.json=new CatalogJson(objectMapper);
        this.source=properties.sourceId();
        this.mapper=mapper;
        this.policy=policy;
        this.authz=authz;
    }

    public record Item(String advertiserId,String adId,String title,String status,String reason,String version,Instant changedAt,List<History> history) {}
    public record History(String version,Instant at,String decision,String reason) {}

    /** 仅投影已完成审核的结果，隐藏内部操作者与命令原文。 */
    private List<History> history(Review row) {
        return mapper.decisions((int)(row.advertiserId()%2),row.advertiserId(),row.adId(),source,row.version())
                .stream().map(d->{
                    var m=json.decode(d.payload(),CatalogFragments.Request.class).mutation();
                    if(m.resourceId()!=row.adId())throw new PublicHttpException(ErrorCode.CATALOG_INCONSISTENT);
                    return new History(Long.toString(d.version()),d.atTime(),m.decision(),m.reason());
                }).toList();
    }
    public record Page(List<Item> items,String nextCursor) {}

    /** 限定授权集合后分别读取两库的前十一条，再按全局广告号合并。 */
    @GetMapping("/api/advertiser/review-queue")
    public ResponseEntity<Page> queue(@RequestParam(required=false) Long owner,@RequestParam(required=false) Long ad,
            @RequestParam(required=false) String status,@RequestParam(defaultValue="0") long cursor,
            @RequestParam(required=false) Instant from,@RequestParam(required=false) Instant to,
            @RequestParam org.springframework.util.MultiValueMap<String,String> params) {
        policy.subject();
        authz.requirePlatform("review");
        if(!Set.of("owner","ad","status","cursor","from","to").containsAll(params.keySet())
                || params.values().stream().anyMatch(v->v.size()!=1 || v.getFirst().isBlank())
                || status!=null && !Set.of("pending_review","approved","rejected").contains(status)
                || cursor<0 || ad!=null && ad<=0 || from!=null && to!=null && !from.isBefore(to))
            throw new PublicHttpException(ErrorCode.BAD_REQUEST);
        var owners=authz.catalogOwners(5000);
        if(owner!=null && !owners.contains(owner))throw new PublicHttpException(ErrorCode.FORBIDDEN);
        if(!policy.capabilities().reliable())throw new PublicHttpException(ErrorCode.CATALOG_NOT_READY);
        var rows=new ArrayList<Review>();
        for(int shard:List.of(0,1)) {
            var ids=owners.stream().filter(id->id%2==shard && (owner==null || owner.equals(id))).toList();
            if(!ids.isEmpty())rows.addAll(mapper.reviews(shard,ids,status,cursor,ad,from,to));
        }
        rows.sort(Comparator.comparingLong(Review::adId));
        var items=rows.stream().limit(10).map(r->new Item(Long.toString(r.advertiserId()),Long.toString(r.adId()),
                r.title(),r.status(),r.reason(),Long.toString(r.version()),r.changedAt(),ad==null?List.of():history(r))).toList();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Page(items,rows.size()>10?items.getLast().adId():null));
    }
}
