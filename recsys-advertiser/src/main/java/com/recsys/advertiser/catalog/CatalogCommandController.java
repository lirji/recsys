package com.recsys.advertiser.catalog;

import com.recsys.platform.security.CommandWindow;
import org.springframework.web.bind.annotation.*;
import org.springframework.security.access.prepost.PreAuthorize;
import java.util.UUID;

/** 稳定owner/开户home查询不暴露原payload、词或actor；权限仍按当前调用者重新核验。 */
@RestController
@PreAuthorize("hasAnyRole('ADVERTISER','ADMIN')")
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name="recsys.ad.catalog.reliability.enabled",havingValue="true")
public class CatalogCommandController {
    private final CatalogWriteRouter router;
    private final CatalogCommandQuery query;
    public CatalogCommandController(CatalogWriteRouter router,CatalogCommandQuery query){this.router=router;this.query=query;}
    @GetMapping("/api/advertiser/{advertiserId}/catalog-commands/{commandId}")
    public View query(@PathVariable long advertiserId,@PathVariable UUID commandId,
                      @RequestParam(required=false) String afterStep,@RequestParam(required=false) String afterEvent,
                      @RequestParam(defaultValue="100") int limit){return view(router.query(advertiserId,commandId),afterStep,afterEvent,limit);}
    @GetMapping("/api/advertiser/catalog-commands/{commandId}")
    public View queryRoot(@PathVariable UUID commandId,@RequestParam(required=false) String afterStep,
                          @RequestParam(required=false) String afterEvent,@RequestParam(defaultValue="100") int limit){return view(router.query(null,commandId),afterStep,afterEvent,limit);}
    private View view(CatalogProtocol.CommandRow row,String afterStep,String afterEvent,int limit){return new View(row.commandId().toString(),row.advertiserId()==null?null:row.advertiserId().toString(),row.state(),row.phase(),row.resultBytes()!=null,row.errorType(),query.summaries(row.key(),afterStep,afterEvent,limit));}
    public record View(String commandId,String advertiserId,String state,String phase,boolean hasResult,String errorType,CatalogCommandQuery.Summary summary) { }

    @org.springframework.beans.factory.annotation.Value("${recsys.security.internal-secret:}")
    private String cursorKey=java.util.UUID.randomUUID().toString();

    /** 按提交时间列出当前主体的命令，单号详情仍须重新鉴权。 */
    @GetMapping({"/api/advertiser/catalog-commands","/api/advertiser/{advertiserId}/catalog-commands"})
    public CommandWindow.Page recent(@PathVariable(required=false) Long advertiserId,
            @RequestParam(required=false) String state, @RequestParam(required=false) java.time.Instant from,
            @RequestParam(required=false) java.time.Instant to, @RequestParam(defaultValue="20") int limit,
            @RequestParam(required=false) String cursor) {
        return router.recent(cursorKey,advertiserId,state,from,to,limit,cursor);
    }
}
