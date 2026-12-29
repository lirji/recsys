package com.recsys.advertiser.pilot;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import static com.recsys.platform.web.PersonalRequests.*;

/** 只显示有明确查看权的模块。客户端动作仅供展示，执行时仍逐条重查权限。 */
@RestController
@ConditionalOnProperty(name="recsys.ad.pilot.admin",havingValue="true")
public final class PilotCapabilitiesController {
    private final PilotAccess access;
    private final boolean campaigns,simulations,conversions,finance;

    /** 每个能力除管理开关外还要求自身开关，缺省不向客户端公布。 */
    public PilotCapabilitiesController(PilotAccess access,@Value("${recsys.ad.pilot.campaigns:false}") boolean campaigns,
             @Value("${recsys.ad.pilot.simulations:false}") boolean simulations,
             @Value("${recsys.ad.pilot.conversions:false}") boolean conversions,
             @Value("${recsys.ad.pilot.finance:false}") boolean finance) {
        this.access=access;
        this.campaigns=campaigns;
        this.simulations=simulations;
        this.conversions=conversions;
        this.finance=finance;
    }

    record Actions(long advertiserId,String traffic,boolean campaignView,boolean campaignEdit,
                   boolean simulationView,boolean simulationRun,boolean conversionView,boolean financeRead,
                   boolean financeMake,boolean financeReview) {}

    /** 广告主身份、范围和操作权限均由服务端交集得到。 */
    @GetMapping(value="/api/advertiser/{owner}/operation-access",produces="application/json")
    public ResponseEntity<JsonNode> current(@PathVariable long owner,HttpServletRequest request) {
        noQuery(request);
        boolean campaign=campaigns && access.allowed(owner,"campaign_view",false);
        boolean simulation=simulations && access.allowed(owner,"simulation_view",false);
        boolean events=conversions && access.allowed(owner,"conversion_view",false);
        boolean funds=finance && access.allowed(owner,"finance_read",false);
        if(!campaign && !simulation && !events && !funds) throw denied();
        return PilotHttp.reply(new Actions(owner,"ISOLATED",campaign,campaign && access.allowed(owner,"campaign_edit",true),
                simulation,simulation && access.allowed(owner,"simulation_run",true),events,funds,
                funds && access.allowed(owner,"finance_make",true),funds && access.allowed(owner,"finance_review",true)),false);
    }
}
