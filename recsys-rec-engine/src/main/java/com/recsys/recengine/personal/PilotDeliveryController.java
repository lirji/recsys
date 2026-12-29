package com.recsys.recengine.personal;

import com.recsys.common.ad.pilot.PilotDelivery.*;
import com.recsys.common.personal.PersonalIdentity;
import com.recsys.common.personal.PreferenceAuthority;
import com.recsys.platform.security.PersonalAccess;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

import static com.recsys.platform.web.PersonalRequests.*;

/** 按本人签发的自然信息流追加受控广告单槽，拒绝替换主体、广告、价格与自然内容。 */
@RestController
@RequestMapping(value="/api/delivery/v1",produces="application/json")
@ConditionalOnProperty(name={"recsys.personal.enabled","recsys.ad.pilot.edge"},havingValue="true")
public final class PilotDeliveryController {
    private final Owner owner;
    private final PersonalAccess access;
    private final VerifiedNaturalDeliveryService natural;
    private final PreferenceAuthority preferences;

    /** 本地与独立 RPC 模式共用同一身份和原始许可证据。 */
    public PilotDeliveryController(Owner owner,PersonalAccess access,VerifiedNaturalDeliveryService natural,PreferenceAuthority preferences) {
        this.owner=owner;
        this.access=access;
        this.natural=natural;
        this.preferences=preferences;
    }

    /** 仅由服务端回查当前仍可用的内容，不采信客户端自然列表。 */
    @PutMapping(value="/operations/{id}",consumes="application/json")
    public ResponseEntity<Delivery> issue(@PathVariable String id,HttpServletRequest req) {
        var actor=access.current();
        UUID command=uuid(id);
        var n=body(req,"scene","placement","size","contextRef");
        var r=new Request(text(n,"placement",128),text(n,"scene",10),number(n,"size",2,50),uuid(text(n,"contextRef",36)));
        input("FEED".equals(r.scene()));
        var context=context(actor,r.contextRef());
        return checked(owner.issue(actor,command,r,context),context);
    }

    /** 撤权、过期与已屏蔽的内容不能借原操作重新展示。 */
    @GetMapping("/operations/{id}")
    public ResponseEntity<Delivery> read(@PathVariable String id,HttpServletRequest req) {
        noQuery(req);
        var actor=access.current();
        var view=owner.operation(actor,uuid(id));
        if(view.slots().isEmpty()) return response(view,view.status()==Status.PREPARED);
        return checked(view,context(actor,view.contextRef()));
    }

    /** 释放未使用资格不依赖当前测量同意，曝光与点击必须重新确认。 */
    @PutMapping(value="/receipts/{id}",consumes="application/json")
    public ResponseEntity<Receipt> receive(@PathVariable String id,HttpServletRequest req) {
        var actor=access.current();
        var n=body(req,"qualificationRef","kind","position","ratioBps","continuousMs","hidden");
        Kind kind;
        try {kind=Kind.valueOf(text(n,"kind",16));}catch(IllegalArgumentException invalid){throw badRequest();}
        int ratio=0,duration=0;
        boolean hidden=false;
        if(kind==Kind.VISIBLE) {
            input(n.path("hidden").isBoolean());
            hidden=n.get("hidden").booleanValue();
            ratio=number(n,"ratioBps",0,10000);
            duration=number(n,"continuousMs",0,300000);
        } else fields(n,"qualificationRef","kind","position");
        if(kind!=Kind.RELEASE && !preferences.read(actor).measure()) throw denied();
        var r=new ReceiptRequest(uuid(text(n,"qualificationRef",36)),kind,number(n,"position",1,50),ratio,duration,hidden);
        return response(owner.receive(actor,uuid(id),r),false);
    }

    /** 只读核对原号，不生成补偿或改变计费。 */
    @GetMapping("/receipts/{id}")
    public ResponseEntity<Receipt> receipt(@PathVariable String id,HttpServletRequest req) {
        noQuery(req);
        return response(owner.receipt(access.current(),uuid(id)),false);
    }

    private Context context(PersonalIdentity actor,UUID id) {
        var view=natural.placementContext(actor,id);
        return new Context(view.items().stream().map(i->Long.parseLong(i.itemId())).toList(),view.expiresAt());
    }

    private static ResponseEntity<Delivery> checked(Delivery v,Context authorized) {
        if(v.slots().stream().anyMatch(s->!s.sponsored() && !authorized.items().contains(Long.parseLong(s.itemId())))) throw denied();
        return response(v,v.status()==Status.PREPARED);
    }
}
