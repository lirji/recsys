package com.recsys.advertiser.pilot;

import com.recsys.advertiser.persistence.mapper.primary.AdvertiserMapper;
import com.recsys.common.error.ErrorCode;
import com.recsys.platform.web.PublicHttpException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import java.time.LocalDate;
import java.util.*;

/** 只读批准批次，不从历史出价或未决义务推导收入。每次下载重新判权。 */
@RestController
@ConditionalOnProperty(name={"recsys.ad.pilot.admin","recsys.ad.pilot.finance","recsys.ad.pilot.daily"},havingValue="true")
public class DailyReportController {
    private final PilotAccess access;
    private final AdvertiserMapper mapper;
    private final String scope,batch;
    private final List<String> exporters;
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(DailyReportController.class);

    public DailyReportController(PilotAccess access,AdvertiserMapper mapper,@Value("${recsys.integration.scope}") String scope,
            @Value("${recsys.ad.pilot.daily-batch}") String batch,@Value("${recsys.ad.pilot.daily-exporters:}") String exporters) {
        this.access=access;
        this.mapper=mapper;
        this.scope=scope;
        if(!batch.matches("[a-zA-Z0-9][a-zA-Z0-9_-]{0,63}"))throw new IllegalArgumentException("批次无效");
        this.batch=batch;
        this.exporters=Arrays.asList(exporters.split(","));
    }

    public record Row(String day,String adId,String impressions,String clicks,String conversions,String postedFen,String pendingFen) {}
    public record Report(String owner,String batch,String currency,String traffic,boolean canExport,List<Row> rows) {}

    /** 单次结果限制三十一日、一千行。超限拒绝，避免部分结果被误作全量。 */
    @GetMapping("/api/advertiser/{owner}/daily-report")
    public ResponseEntity<Report> read(@PathVariable long owner,@RequestParam LocalDate start,@RequestParam LocalDate end,
            @RequestParam(required=false) Long ad,@RequestParam(required=false) String download,
            @RequestParam org.springframework.util.MultiValueMap<String,String> params) {
        String actor=access.require(owner,"finance_read",false);
        if(!Set.of("start","end","ad","download").containsAll(params.keySet())
                || params.values().stream().anyMatch(v->v.size()!=1 || v.getFirst().isBlank())
                || end.isBefore(start) || end.toEpochDay()-start.toEpochDay()>30 || ad!=null && ad<1)
            throw new PublicHttpException(ErrorCode.BAD_REQUEST);
        boolean allowed=exporters.contains(actor);
        if(download!=null) {
            LOG.info("隔离日报申请 actor={} owner={} batch={} start={} end={} ad={}",actor,owner,batch,start,end,ad);
            if(!allowed || !batch.equals(download))throw new PublicHttpException(ErrorCode.FORBIDDEN);
        }
        var days=mapper.daily(scope,batch,owner,start,end,ad);
        if(days.size()>1000)throw new PublicHttpException(ErrorCode.BAD_REQUEST);
        var rows=days.stream().map(d->new Row(d.day().toString(),Long.toString(d.ad()),Long.toString(d.impressions()),
                Long.toString(d.clicks()),Long.toString(d.conversions()),Long.toString(d.posted()),Long.toString(d.pending()))).toList();
        if(!actor.equals(access.require(owner,"finance_read",false)))throw new PublicHttpException(ErrorCode.FORBIDDEN);
        if(download!=null)LOG.info("隔离日报下载响应 actor={} owner={} batch={} rows={}",actor,owner,batch,rows.size());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Report(Long.toString(owner),batch,"CNY","ISOLATED",allowed,rows));
    }
}
