package com.recsys.advertiser.catalog;

import com.fasterxml.jackson.databind.JsonNode;
import com.recsys.advertiser.pilot.PilotAccess;
import com.recsys.advertiser.pilot.PilotHttp;
import com.recsys.common.ad.pilot.CampaignBook.*;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import static com.recsys.advertiser.catalog.CatalogWriteRouter.*;
import static com.recsys.platform.web.PersonalRequests.*;

/** 计划命令明确绑定广告主和目录命令头。每次读取重新计算当前权限。 */
@RestController
@ConditionalOnProperty(name={"recsys.ad.pilot.admin","recsys.ad.pilot.campaigns"},havingValue="true")
@RequestMapping(value="/api/advertiser/{owner}",produces="application/json")
public final class CampaignController {
    private final CampaignService service;
    private final PilotAccess access;

    /** 复用原可靠目录的双片校验和调用预算。 */
    public CampaignController(CampaignService service,PilotAccess access) {
        this.service=service;
        this.access=access;
    }

    /** 同一意图仅允许原主体原号重放。 */
    @PutMapping(value="/campaign-commands/{id}",consumes="application/json")
    public ResponseEntity<JsonNode> command(@PathVariable long owner,@PathVariable String id,HttpServletRequest request) {
        CatalogHttpPolicy.validateHeaders(request,false);
        input(id.equals(request.getHeader(COMMAND_HEADER)) && Long.toString(owner).equals(request.getHeader(OWNER_HEADER)));
        var actor=access.require(owner,"campaign_edit",true);
        var body=PilotHttp.command(request,Request.class);
        CatalogCallBudget.begin();
        try {
            var result=service.submit(owner,actor,uuid(id),body);
            return PilotHttp.reply(result,result.phase()==Phase.PENDING);
        } finally {CatalogCallBudget.end();}
    }

    /** 核对目录提交与投放端应用阶段，查询无重新提交副作用。 */
    @GetMapping("/campaign-commands/{id}")
    public ResponseEntity<JsonNode> receipt(@PathVariable long owner,@PathVariable String id,HttpServletRequest request) {
        noQuery(request);
        access.require(owner,"campaign_view",false);
        return PilotHttp.reply(service.get(owner,uuid(id)),false);
    }

    /** 只读计划页，包含继承、传播和自身限制。 */
    @GetMapping("/campaigns")
    public ResponseEntity<JsonNode> plans(@PathVariable long owner,@RequestParam(required=false) State state,
            @RequestParam(defaultValue="0") long cursor,@RequestParam(defaultValue="20") int limit,HttpServletRequest request) {
        return page(owner,Kind.CAMPAIGN,null,null,state,cursor,limit,request);
    }

    /** 单计划与分页共享同一生效判定。 */
    @GetMapping("/campaigns/{plan}")
    public ResponseEntity<JsonNode> plan(@PathVariable long owner,@PathVariable long plan,HttpServletRequest request) {
        noQuery(request);
        return page(owner,Kind.CAMPAIGN,null,plan,null,0,1,request);
    }

    /** 归属关系不能由查询参数覆盖。 */
    @GetMapping("/campaigns/{plan}/groups")
    public ResponseEntity<JsonNode> groups(@PathVariable long owner,@PathVariable long plan,
            @RequestParam(required=false) State state,@RequestParam(defaultValue="0") long cursor,
            @RequestParam(defaultValue="20") int limit,HttpServletRequest request) {
        return page(owner,Kind.GROUP,plan,null,state,cursor,limit,request);
    }

    /** 深链必须在同一广告主、同一计划下核验组归属，不能用其他计划的组拼接详情。 */
    @GetMapping("/campaigns/{plan}/groups/{group}")
    public ResponseEntity<JsonNode> group(@PathVariable long owner,@PathVariable long plan,
            @PathVariable long group,HttpServletRequest request) {
        noQuery(request);
        return page(owner,Kind.GROUP,plan,group,null,0,1,request);
    }

    /** 绑定只暴露已核对过的目录版本。 */
    @GetMapping("/groups/{group}/ads")
    public ResponseEntity<JsonNode> ads(@PathVariable long owner,@PathVariable long group,
            @RequestParam(defaultValue="0") long cursor,@RequestParam(defaultValue="20") int limit,HttpServletRequest request) {
        return page(owner,Kind.AD,group,null,null,cursor,limit,request);
    }

    private ResponseEntity<JsonNode> page(long owner,Kind kind,Long parent,Long item,State state,
                                          long cursor,int limit,HttpServletRequest req) {
        if(kind==Kind.AD) PilotHttp.query(req,"cursor","limit");
        else PilotHttp.query(req,"state","cursor","limit");
        access.require(owner,"campaign_view",false);
        boolean writable=access.allowed(owner,"campaign_edit",true);
        return PilotHttp.reply(service.page(owner,kind,parent,item,state,cursor,limit,writable),false);
    }
}
