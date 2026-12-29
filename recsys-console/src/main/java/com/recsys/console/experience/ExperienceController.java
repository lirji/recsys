package com.recsys.console.experience;

import com.recsys.console.persistence.mapper.primary.ExperienceMapper;
import com.recsys.console.persistence.mapper.primary.ExperienceMapper.Row;
import com.recsys.platform.security.ResourceAccess;
import com.recsys.platform.web.PublicHttpException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.util.*;
import static com.recsys.common.error.ErrorCode.*;

/** 管理员试点。接收、读取和清理各自控制，接收无重试和明细留存。 */
@RestController
@RequestMapping(value="/api/console/experience",produces="application/json")
@ConditionalOnProperty(name="recsys.console.experience.enabled",havingValue="true")
public class ExperienceController {
    private final ExperienceMapper mapper;
    private final ResourceAccess access;
    private final TransactionTemplate transaction;
    private final boolean send;
    private final boolean read;
    private final Map<List<String>,Integer> quotas=new HashMap<>();
    private long lastMinute;

    public ExperienceController(ExperienceMapper mapper, ResourceAccess access, PlatformTransactionManager manager,
            @Value("${recsys.console.experience.send:false}") boolean send,
            @Value("${recsys.console.experience.read:false}") boolean read,
            java.util.Optional<ExperienceCleanup> cleanup) {
        if (send && cleanup.isEmpty()) {
            throw new IllegalStateException("开启体验采集前须先配置独立的过期清理任务");
        }
        this.mapper=mapper;
        this.access=access;
        this.transaction=new TransactionTemplate(manager);
        this.transaction.setTimeout(4);
        this.send=send;
        this.read=read;
    }

    /** 身份只存在本进程短期限流表中，拒绝时不逐出其他主体的配额。 */
    private synchronized void reserve(long minute,String subject,ExperienceBatch batch, int limit) {
        if (minute>lastMinute) { quotas.clear(); lastMinute=minute; }
        var key=List.of(subject,batch.build());
        int used=quotas.getOrDefault(key,0);
        if (minute!=lastMinute || (used==0 && quotas.size()>=4096) || limit-used<batch.size())
            throw new PublicHttpException(TOO_MANY_REQUESTS);
        quotas.put(key,used+batch.size());
    }

    /** 即使没有下一批请求也释放限流身份。使用与准入相同的数据库时钟。 */
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay=60000)
    public void expireQuotas() {
        if (!send) return;
        synchronized (this) {
            if (quotas.isEmpty()) return;
        }
        long now=mapper.minute();
        synchronized (this) {
            if (now>lastMinute) quotas.clear();
        }
    }

    /** 锁定批准记录后再校验策略及全局速率。部分失败整批回滚。 */
    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping(value="/batches",consumes="application/json")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void receive(HttpServletRequest request) throws IOException {
        if (!send) throw new PublicHttpException(FORBIDDEN);
        String actor=access.actor(), scope=access.scope();
        if (request.getQueryString()!=null || request.getContentLengthLong()>32768
                || request.getHeader("Content-Encoding")!=null) throw new PublicHttpException(BAD_REQUEST);
        var batch=ExperienceBatch.parse(request.getInputStream().readNBytes(32769));
        access.require("experience",batch.build(),"send");
        try {
            transaction.executeWithoutResult(status -> {
                var policy=mapper.lockApproved(scope,batch.build());
                if (mapper.overdue(scope)) throw new PublicHttpException(SERVICE_UNAVAILABLE);
                if (policy==null || batch.rate().compareTo(policy.rate())!=0) throw new PublicHttpException(FORBIDDEN);
                if (batch.bytes()>policy.byteLimit()) throw new PublicHttpException(BAD_REQUEST);
                var routes=Arrays.asList(policy.routes().split(","));
                var metrics=Arrays.asList(policy.metrics().split(","));
                for (var bucket:batch.groups().keySet()) {
                    if (!routes.contains(bucket.routeTemplate()) || !metrics.contains(bucket.metric()))
                        throw new PublicHttpException(FORBIDDEN);
                }
                long minute=mapper.minute();
                reserve(minute,actor,batch,policy.actorLimit());
                if (mapper.used(scope,batch.build(),minute)>policy.buildLimit()-batch.size())
                    throw new PublicHttpException(TOO_MANY_REQUESTS);
                batch.groups().forEach((bucket,n)->{
                    if (mapper.add(scope,policy.version(),minute,bucket,n)!=1)
                        throw new PublicHttpException(FORBIDDEN);
                });
            });
        } catch (DataAccessException | TransactionException failure) {
            throw new PublicHttpException(SERVICE_UNAVAILABLE);
        }
    }

    public record Summary(long fromMs,long toMs,List<Row> rows) {}

    /** 仅查询完整分钟，先限定授权构建再按获批阈值抑制小组。 */
    @PreAuthorize("hasRole('ADMIN')")
    @GetMapping("/summary")
    public Summary summary(@RequestParam org.springframework.util.MultiValueMap<String,String> params) {
        if (!read) throw new PublicHttpException(FORBIDDEN);
        if (params.size()!=1 || !params.containsKey("window") || params.get("window").size()!=1)
            throw new PublicHttpException(BAD_REQUEST);
        long minutes=switch(params.getFirst("window")) {
            case "15m" -> 15;
            case "1h" -> 60;
            case "24h" -> 1440;
            default -> throw new PublicHttpException(BAD_REQUEST);
        };
        access.actor();
        String scope=access.scope();
        try {
            var builds=mapper.readable(scope);
            if (builds.size()>32) throw new PublicHttpException(SERVICE_UNAVAILABLE);
            var granted=builds.stream().filter(b->access.allows("experience",b,"view")).toList();
            if (granted.isEmpty()) throw new PublicHttpException(FORBIDDEN);
            long to=mapper.minute(), from=to-minutes*60000L;
            var rows=mapper.summary(scope,granted,from,to);
            if (rows.size()>500) throw new PublicHttpException(SERVICE_UNAVAILABLE);
            long total=0;
            for (Row row:rows) {
                if (row.count()<=0 || row.count()>9007199254740991L-total)
                    throw new PublicHttpException(SERVICE_UNAVAILABLE);
                total+=row.count();
            }
            return new Summary(from,to,rows);
        } catch (DataAccessException failure) {
            throw new PublicHttpException(SERVICE_UNAVAILABLE);
        }
    }
}
