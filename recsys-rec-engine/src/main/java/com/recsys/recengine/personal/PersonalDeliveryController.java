package com.recsys.recengine.personal;

import com.recsys.common.personal.PersonalProof;
import com.recsys.common.personal.PersonalSession;
import com.recsys.common.personal.PreferenceAuthority;
import com.recsys.common.personal.Preferences;
import com.recsys.platform.security.PersonalAccess;
import com.recsys.recengine.personal.PersonalViews.*;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.*;

import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import static com.recsys.platform.web.PersonalRequests.*;

/** 本人请求仅接受业务参数，不使用前端用户号、身份、实验臂、授权、计费或类目。 */
@RestController
@ConditionalOnProperty(name="recsys.personal.enabled",havingValue="true")
@RequestMapping(produces="application/json")
public class PersonalDeliveryController {
    private final PersonalAccess access;
    private final VerifiedNaturalDeliveryService deliveries;
    private final PreferenceAuthority users;

    public PersonalDeliveryController(PersonalAccess access,VerifiedNaturalDeliveryService deliveries,PreferenceAuthority users) {
        this.access=access;
        this.deliveries=deliveries;
        this.users=users;
    }

    /** 接受试点场景，其他场景和未知参数明确拒绝。 */
    @PutMapping(value="/api/me/deliveries/{id}",consumes="application/json")
    public ResponseEntity<View> issue(@PathVariable String id,HttpServletRequest request) {
        var p=access.current();
        var data=body(request,"scene","size","query","sessionRef","imageRef");
        String scene=text(data,"scene",12);
        String query=data.has("query")?text(data,"query",128):null;
        return reply(deliveries.issue(p,new VerifiedNaturalDeliveryService.Request(uuid(id),scene,number(data,"size",1,50),query,
                data.has("sessionRef")?uuid(text(data,"sessionRef",36)):null,
                data.has("imageRef")?uuid(text(data,"imageRef",36)):null)));
    }

    /** 丢响应、刷新或新设备恢复均按原命令号读取。 */
    @GetMapping("/api/me/deliveries/{id}")
    public ResponseEntity<View> read(@PathVariable String id,HttpServletRequest request) {
        noQuery(request);
        return reply(deliveries.read(access.current(),uuid(id)));
    }

    /** 理由仅限已签发交付中的可见物品，不提供内部特征。 */
    @GetMapping("/api/me/deliveries/{id}/reasons/{item}")
    public ResponseEntity<Explanation> reason(@PathVariable String id,@PathVariable String item,HttpServletRequest request) {
        noQuery(request);
        input(item.matches("[1-9][0-9]{0,18}"));
        long itemId;
        try { itemId=Long.parseLong(item); }
        catch(NumberFormatException invalid) { throw badRequest(); }
        return response(deliveries.reason(access.current(),uuid(id),itemId),false);
    }

    /** 分页锚定当前本人版本及最后一个有效规则，变化后要求从首批重读。 */
    @GetMapping("/api/me/preferences")
    public ResponseEntity<Page> preferences(@RequestParam MultiValueMap<String,String> args) {
        var person=access.current();
        input(args.isEmpty() || args.keySet().equals(Set.of("cursor")) && args.get("cursor").size()==1);
        var s=users.read(person);
        int start=0;
        if(!args.isEmpty()) {
            String[] parts=Objects.requireNonNullElse(args.getFirst("cursor"),"").split("/",-1);
            input(parts.length==2);
            if(!Long.toString(s.revision()).equals(parts[0])) throw conflict();
            var last=uuid(parts[1]);
            while(start<s.rules().size() && !last.equals(s.rules().get(start).ruleId())) start++;
            if(start==s.rules().size()) throw conflict();
            start++;
        }
        int end=Math.min(start+30,s.rules().size());
        var rules=s.rules().subList(start,end).stream().map(r->new Rule(r.ruleId().toString(),r.kind().name(),
                r.kind()==Preferences.Kind.LESS_CATEGORY?"CATEGORY":"ITEM",r.target(),r.expiresMs(),Long.toString(r.version()))).toList();
        String next=end<s.rules().size()?s.revision()+"/"+rules.getLast().ruleId():null;
        return response(new Page(Long.toString(s.revision()),s.writable(),deliveries.sessionsAllowed(person,s),rules,next),false);
    }

    /** 对已完成意图优先查重，再核对当前交付与内部冻结类目，保证屏蔽后仍能回查成功结果。 */
    @PutMapping(value="/api/me/preference-commands/{id}",consumes="application/json")
    public ResponseEntity<Receipt> change(@PathVariable String id,HttpServletRequest request) {
        var p=access.current();
        var op=uuid(id);
        var data=body(request,"kind","expectedVersion","deliveryId","itemId","ruleId");
        Preferences.Kind kind;
        try { kind=Preferences.Kind.valueOf(text(data,"kind",20)); }
        catch(IllegalArgumentException bad) { throw badRequest(); }
        long version=decimal(data,"expectedVersion",true);
        UUID delivery=null;
        Long item=null;
        UUID rule=null;
        if(kind==Preferences.Kind.REVOKE) {
            fields(data,"kind","expectedVersion","ruleId");
            rule=uuid(text(data,"ruleId",36));
        } else {
            fields(data,"kind","expectedVersion","deliveryId","itemId");
            delivery=uuid(text(data,"deliveryId",36));
            item=decimal(data,"itemId",false);
        }
        var existing=users.find(p,op);
        if(existing.isPresent()) {
            if(!existing.get().intent().equals(Preferences.Change.intent(version,kind,delivery,item,rule))) throw conflict();
            return receipt(existing.get());
        }
        var prefs=users.read(p);
        if(!prefs.writable()) throw denied();
        if(prefs.revision()!=version) throw conflict();
        String category=null;
        if(delivery!=null) {
            var target=deliveries.target(p,prefs,delivery,item);
            if(kind==Preferences.Kind.LESS_CATEGORY) {
                category=target.category();
                if(category==null || category.isBlank() || !category.equals(category.strip())) throw conflict();
            }
        }
        return receipt(users.change(p,new Preferences.Change(op,version,kind,delivery,item,category,rule)));
    }

    /** 只回传原规则号和版本，不暴露原意图摘要。 */
    @GetMapping("/api/me/preference-commands/{id}")
    public ResponseEntity<Receipt> lookup(@PathVariable String id,HttpServletRequest request) {
        noQuery(request);
        return receipt(users.find(access.current(),uuid(id)).orElseThrow(()->missing()));
    }

    /** 仅受理行为服务的独立会话授权核验，不在服务间透传终端令牌。 */
    @PostMapping(value="/internal/personal/session-permit",consumes="application/json")
    public ResponseEntity<PersonalSession.Permit> permit(@RequestBody PersonalSession.Target t,HttpServletRequest request) {
        access.service("recsys-behavior",t.person());
        noQuery(request);
        return response(deliveries.permit(t),false);
    }

    /** 不挂网关的内部回查。传递完整资格引用，拒绝直接转发浏览器身份。 */
    @PostMapping(value="/internal/personal/verify",consumes="application/json")
    public ResponseEntity<PersonalProof> verify(@RequestBody PersonalProof.Request criteria,HttpServletRequest request) {
        access.service("recsys-behavior",criteria.person());
        noQuery(request);
        return response(deliveries.proof(criteria),false);
    }

    private static ResponseEntity<View> reply(View v) { return response(v,"PENDING".equals(v.state())); }
    private static ResponseEntity<Receipt> receipt(Preferences.Receipt r) {
        return response(new Receipt(r.commandId().toString(),"COMPLETED",r.kind().name(),r.ruleId().toString(),
                Long.toString(r.version())),false);
    }
}
