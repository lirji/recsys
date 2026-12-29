package com.recsys.advertiser.pilot;

import com.fasterxml.jackson.databind.JsonNode;
import com.recsys.common.ad.pilot.PilotConversions.*;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import static com.recsys.advertiser.pilot.PilotHttp.*;
import static com.recsys.platform.web.PersonalRequests.*;

/** 服务器专用原号入口，仅提交真实性已验证的来源和去标识化结果。 */
@RestController
@RequestMapping(value="/api/partners/v1",produces="application/json")
@ConditionalOnProperty(name={"recsys.ad.pilot.admin","recsys.ad.pilot.partners.enabled"},havingValue="true")
public final class ConversionInboxController {
    private final PartnerCertificates peers;
    private final Inbox inbox;

    /** 来源配置与广告库接收策略需要分别匹配。 */
    public ConversionInboxController(PartnerCertificates peers,Inbox inbox) {
        this.peers=peers;
        this.inbox=inbox;
    }

    /** 按业务原号接收，待关联返回 202。 */
    @PutMapping(value="/conversions/{id}",consumes="application/json")
    public ResponseEntity<JsonNode> conversion(@PathVariable String id,HttpServletRequest req) {
        var result=inbox.receive(peers.resolve(req),uuid(id),command(req,Request.class));
        return reply(result,result.nextCheckAt()!=null);
    }

    /** 无法确认上次结果时先查原号。 */
    @GetMapping("/conversions/{id}")
    public ResponseEntity<JsonNode> read(@PathVariable String id,HttpServletRequest req) {
        noQuery(req);
        return reply(inbox.query(peers.resolve(req),uuid(id)),false);
    }

    /** 两组独立结果不要求曝光凭证，每个事件有独立水位和证据摘要。 */
    @PutMapping(value="/trial-results/{id}",consumes="application/json")
    public ResponseEntity<Void> outcome(@PathVariable String id,HttpServletRequest req) {
        inbox.observe(peers.resolve(req),uuid(id),command(req,Outcome.class));
        return ResponseEntity.noContent().cacheControl(org.springframework.http.CacheControl.noStore()).build();
    }
}
