package com.recsys.behavior.personal;

import com.fasterxml.jackson.databind.JsonNode;
import com.recsys.behavior.personal.SessionEventService.*;
import com.recsys.common.personal.PersonalSession.*;
import com.recsys.platform.security.PersonalAccess;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import static com.recsys.platform.web.PersonalRequests.*;

/** 会话开关及增量接口。用户号、设备、类目、接收时间和增益权重不由客户端指定。 */
@RestController
@ConditionalOnProperty(name={"recsys.personal.enabled","recsys.personal.sessions-enabled"},havingValue="true")
@RequestMapping(produces="application/json")
public class SessionEventController {
    private final SessionEventService events;
    private final PersonalAccess access;

    public SessionEventController(SessionEventService events,PersonalAccess access) { this.events=events;this.access=access; }

    /** 签发和关闭均按原命令号回查。 */
    @PutMapping(value="/api/me/sessions/{id}",consumes="application/json")
    public ResponseEntity<Reply> control(@PathVariable String id,HttpServletRequest request) {
        var p=access.current();
        var n=body(request,"action","sessionRef");
        Action action;
        try { action=Action.valueOf(text(n,"action",5)); }
        catch(IllegalArgumentException invalid) { throw badRequest(); }
        return response(events.control(p,uuid(id),action,n.has("sessionRef")?uuid(text(n,"sessionRef",36)):null),false);
    }

    /** 仅受理单个真实前台区间和对应的已验证交付。 */
    @PutMapping(value="/api/me/session-events/{id}",consumes="application/json")
    public ResponseEntity<Reply> event(@PathVariable String id,HttpServletRequest request) {
        var p=access.current();
        var n=body(request,"sessionRef","seq","deliveryId","itemId","kind","occurredAt","durationMs","visible","focused");
        Kind kind;
        try { kind=Kind.valueOf(text(n,"kind",8)); }
        catch(IllegalArgumentException invalid) { throw badRequest(); }
        var ts=n.path("occurredAt");
        input(ts.isIntegralNumber() && ts.canConvertToLong());
        return response(events.submit(p,uuid(id),new Event(uuid(text(n,"sessionRef",36)),number(n,"seq",1,Integer.MAX_VALUE),
                uuid(text(n,"deliveryId",36)),decimal(n,"itemId",false),kind,ts.longValue(),number(n,"durationMs",0,60000),
                flag(n,"visible"),flag(n,"focused"))),false);
    }

    /** 两种命令按路径区分，不能跨类型读取。 */
    @GetMapping("/api/me/{kind:sessions|session-events}/{id}")
    public ResponseEntity<Reply> lookup(@PathVariable String kind,@PathVariable String id,HttpServletRequest request) {
        noQuery(request);
        return response(events.find(access.current(),uuid(id),"session-events".equals(kind)),false);
    }

    /** 内部接口仅供引擎读取最新代，个人令牌不能调用。 */
    @PostMapping(value="/internal/personal/session-context",consumes="application/json")
    public ResponseEntity<Context> context(@RequestBody Owner owner,HttpServletRequest request) {
        noQuery(request);access.service("recsys-rec-engine",owner.person());
        return response(events.context(owner),false);
    }

    private static boolean flag(JsonNode n,String name) {
        input(n.path(name).isBoolean());return n.path(name).booleanValue();
    }
}
