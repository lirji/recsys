package com.recsys.advertiser.pilot;

import com.fasterxml.jackson.databind.JsonNode;
import com.recsys.proto.pilot.PilotClient;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import static com.recsys.advertiser.pilot.PilotHttp.*;
import static com.recsys.platform.web.PersonalRequests.*;

/** 管理面仅开放受权结果和原因，不提供模拟服务器回传的写接口。 */
@RestController
@ConditionalOnProperty(name={"recsys.ad.pilot.admin","recsys.ad.pilot.conversions"},havingValue="true")
@RequestMapping(value="/api/advertiser/{owner}/conversion-events",produces="application/json")
public final class ConversionEventsController {
    private final PilotClient client;
    private final PilotAccess access;

    /** 归属和独立查看权限每次重新检查。 */
    public ConversionEventsController(PilotClient client,PilotAccess access) {this.client=client;this.access=access;}

    /** 管理引用和来源事件号分离。 */
    @GetMapping("/{id}")
    public ResponseEntity<JsonNode> event(@PathVariable long owner,@PathVariable String id,HttpServletRequest req) {
        noQuery(req);
        access.require(owner,"conversion_view",false);
        return reply(client.detail(owner,uuid(id)),false);
    }

    /** 服务端按审批范围和接收时间分页。 */
    @GetMapping
    public ResponseEntity<JsonNode> page(@PathVariable long owner,@RequestParam long startMs,@RequestParam long endMs,
            @RequestParam(required=false) String cursor,@RequestParam(defaultValue="20") int limit,HttpServletRequest req) {
        query(req,"startMs","endMs","cursor","limit");
        access.require(owner,"conversion_view",false);
        return reply(client.results(owner,cursor,startMs,endMs,limit),false);
    }
}
