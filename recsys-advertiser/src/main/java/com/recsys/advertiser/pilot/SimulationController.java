package com.recsys.advertiser.pilot;

import com.fasterxml.jackson.databind.JsonNode;
import com.recsys.common.ad.pilot.SimulationSpec.*;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import static com.recsys.advertiser.pilot.PilotHttp.*;
import static com.recsys.platform.web.PersonalRequests.*;

/** 授权的模拟控制台。没有路径能从回放结果直接变更出价或发起投放。 */
@RestController
@RequestMapping(value="/api/advertiser/{owner}",produces="application/json")
@ConditionalOnProperty(name={"recsys.ad.pilot.admin","recsys.ad.pilot.simulations"},havingValue="true")
public final class SimulationController {
    private final SimulationService service;
    private final PilotAccess access;

    /** 对管理权限和运行权限取交集。 */
    public SimulationController(SimulationService service,PilotAccess access) {
        this.service=service;
        this.access=access;
    }

    /** 输入和历史按批准的广告主独立分页。 */
    @GetMapping({"/simulations","/simulations/inputs"})
    public ResponseEntity<JsonNode> history(@PathVariable long owner,@RequestParam(defaultValue="0") long cursor,
            @RequestParam(defaultValue="10") int limit,HttpServletRequest req) {
        access.require(owner,"simulation_view",false);
        query(req,"cursor","limit");
        return reply(req.getRequestURI().endsWith("/inputs")?service.inputs(owner,cursor,limit):
                service.history(owner,cursor,limit),false);
    }

    /** 详情只含版本、假设和估计的汇总。 */
    @GetMapping("/simulations/{id}")
    public ResponseEntity<JsonNode> detail(@PathVariable long owner,@PathVariable String id,HttpServletRequest req) {
        access.require(owner,"simulation_view",false);
        noQuery(req);
        return reply(service.get(owner,uuid(id)),false);
    }

    /** 查询未知结果时使用原号，无启动或取消副作用。 */
    @GetMapping("/simulation-commands/{id}")
    public ResponseEntity<JsonNode> commandState(@PathVariable long owner,@PathVariable String id,HttpServletRequest req) {
        access.require(owner,"simulation_view",false);
        noQuery(req);
        return reply(service.command(owner,uuid(id)),false);
    }

    /** 启动和取消都以不可复用的原号提交。 */
    @PutMapping(value="/simulation-commands/{id}",consumes="application/json")
    public ResponseEntity<JsonNode> submit(@PathVariable long owner,@PathVariable String id,HttpServletRequest req) {
        access.require(owner,"simulation_view",false);
        var actor=access.require(owner,"simulation_run",true);
        var receipt=service.submit(owner,actor,uuid(id),command(req,Command.class));
        return reply(receipt,receipt.state()==State.QUEUED || receipt.state()==State.RUNNING);
    }
}
