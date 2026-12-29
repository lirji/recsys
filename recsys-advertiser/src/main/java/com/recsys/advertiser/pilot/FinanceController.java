package com.recsys.advertiser.pilot;

import com.fasterxml.jackson.databind.JsonNode;
import com.recsys.common.ad.pilot.PilotFinance.*;
import com.recsys.proto.pilot.PilotClient;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import static com.recsys.advertiser.pilot.PilotHttp.*;
import static com.recsys.platform.web.PersonalRequests.*;

/** 隔离财务管理，浏览器不能提交入账结果、审批人或凭证。 */
@RestController
@ConditionalOnProperty(name={"recsys.ad.pilot.admin","recsys.ad.pilot.finance"},havingValue="true")
@RequestMapping(value="/api/advertiser/{owner}/finance",produces="application/json")
public final class FinanceController {
    private final PilotClient client;
    private final PilotAccess access;

    /** 资金操作只经有独立身份的服务接口提交到投放库。 */
    public FinanceController(PilotClient client,PilotAccess access) {this.client=client;this.access=access;}

    /** 受理命令永远不会直接触发外部支付。 */
    @PutMapping(value="/commands/{id}",consumes="application/json")
    public ResponseEntity<JsonNode> submit(@PathVariable long owner,@PathVariable String id,HttpServletRequest request) {
        var r=command(request,Request.class);
        input(r.accountId()==owner && r.action()!=null);
        var actor=access.operator(owner,switch(r.action()) {
            case REJECT,APPROVE -> Role.REVIEWER;
            default -> Role.MAKER;
        });
        var receipt=client.submit(owner,actor,uuid(id),r);
        return reply(receipt,receipt.state()==State.REVIEW || receipt.state()==State.QUEUED || receipt.state()==State.UNKNOWN);
    }

    /** 按原号恢复受理状态。 */
    @GetMapping("/commands/{id}")
    public ResponseEntity<JsonNode> receipt(@PathVariable long owner,@PathVariable String id,HttpServletRequest request) {
        noQuery(request);
        return reply(client.get(owner,access.operator(owner,Role.READER),uuid(id)),false);
    }

    /** 冻结、退款、在途与可用余额分开呈现。 */
    @GetMapping("/accounts/{id}")
    public ResponseEntity<JsonNode> balance(@PathVariable long owner,@PathVariable long id,HttpServletRequest request) {
        noQuery(request);
        if(id!=owner) throw denied();
        return reply(client.balance(owner,access.operator(owner,Role.READER)),false);
    }

    /** 审批、凭证和账期各自查询。 */
    @GetMapping("/{route:commands|entries|statements}")
    public ResponseEntity<JsonNode> page(@PathVariable long owner,@PathVariable String route,
            @RequestParam(required=false) String cursor,@RequestParam(defaultValue="20") int limit,HttpServletRequest req) {
        query(req,"cursor","limit");
        var actor=access.operator(owner,Role.READER);
        return reply(switch(route) {
            case "commands" -> client.commands(owner,actor,cursor,limit);
            case "entries" -> client.entries(owner,actor,cursor,limit);
            case "statements" -> client.statements(owner,actor,cursor,limit);
            default -> throw badRequest();
        },false);
    }
}
