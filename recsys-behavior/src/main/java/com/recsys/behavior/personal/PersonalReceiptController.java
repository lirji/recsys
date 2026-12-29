package com.recsys.behavior.personal;

import com.fasterxml.jackson.databind.JsonNode;
import com.recsys.behavior.personal.VerifiedReceiptService.*;
import com.recsys.platform.security.PersonalAccess;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import static com.recsys.platform.web.PersonalRequests.*;

/** 只接受可见证据或原交付点击。主体、物品、位置、实验臂和服务端受理时间全部由服务确定。 */
@RestController
@ConditionalOnProperty(name="recsys.personal.enabled",havingValue="true")
@RequestMapping(value="/api/me/receipts",produces="application/json")
public class PersonalReceiptController {
    private final PersonalAccess access;
    private final VerifiedReceiptService receipts;

    public PersonalReceiptController(PersonalAccess access,VerifiedReceiptService receipts) {
        this.access=access;
        this.receipts=receipts;
    }

    /** 客户端自行报告的时间、来源和归因版本不得越过白名单。 */
    @PutMapping(value="/{id}",consumes="application/json")
    public ResponseEntity<Reply> submit(@PathVariable String id,HttpServletRequest request) {
        var p=access.current();
        var n=body(request,"kind","receiptRef","exposureId","policyVersion","minRatioBps","durationMs","visible","focused");
        String kind=text(n,"kind",10);
        Evidence evidence=null;
        if("VISIBLE".equals(kind)) {
            evidence=new Evidence(number(n,"minRatioBps",0,10000),number(n,"durationMs",0,86400000),
                    flag(n,"visible"),flag(n,"focused"));
        } else {
            input("CLICK".equals(kind));
            fields(n,"kind","receiptRef","exposureId","policyVersion");
        }
        var result=receipts.submit(p,new Command(uuid(id),Kind.valueOf(kind),uuid(text(n,"receiptRef",36)),
                uuid(text(n,"exposureId",36)),text(n,"policyVersion",64),evidence));
        return response(result,result.state()==State.PENDING);
    }

    /** 回查本人命令，早到点击仍在等待合法可见时返回 202。 */
    @GetMapping("/{id}")
    public ResponseEntity<Reply> lookup(@PathVariable String id,HttpServletRequest request) {
        noQuery(request);
        Reply result=receipts.find(access.current(),uuid(id));
        return response(result,result.state()==State.PENDING);
    }

    private static boolean flag(JsonNode n,String field) {
        input(n.path(field).isBoolean());
        return n.path(field).booleanValue();
    }
}
