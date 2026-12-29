package com.recsys.proto;

import com.recsys.common.personal.PersonalIdentity;
import com.recsys.common.personal.Preferences.*;
import com.recsys.proto.user.v1.*;

import java.util.Optional;
import java.util.UUID;

/** 单独的窄协议。设备会话、原始登录声明、权限字符串和内部用户号均不能作为客户端请求输入。 */
public final class PreferenceWire {
    private PreferenceWire() {}

    /** 只接受规范 UUID，禁止两个文本命令号对应同一记录。 */
    public static UUID uuid(String text) {
        UUID id=UUID.fromString(text);
        if(!id.toString().equals(text)) throw invalid();
        return id;
    }

    /** 编码主体及来源。 */
    public static PersonalScope owner(PersonalIdentity p) {
        return PersonalScope.newBuilder().setScope(p.scope()).setSubjectRef(p.subject()).setSourceRef(p.source()).build();
    }

    /** 用户服务只按授权绑定解内部用户号。 */
    public static PersonalIdentity person(PersonalScope p) {
        return new PersonalIdentity(p.getScope(),p.getSubjectRef(),p.getSourceRef(),PersonalIdentity.NO_DEVICE);
    }

    /** 随完整集合回传条目数和主体以供下游核验。 */
    public static PreferenceSnapshot snapshot(PersonalScope p,Snapshot s) {
        var result=PreferenceSnapshot.newBuilder().setOwner(p).setUserId(s.userId()).setVersion(s.revision())
                .setWritable(s.writable()).setMeasure(s.measure()).setSessions(s.sessions()).setTotal(s.rules().size());
        for(var r:s.rules()) {
            var entry=PreferenceEntry.newBuilder().setRuleId(r.ruleId().toString()).setKind(r.kind().name())
                    .setTarget(r.target()).setPermille(r.permille()).setVersion(r.version());
            if(r.expiresMs()!=null) entry.setExpiresMs(r.expiresMs());
            result.addRules(entry);
        }
        return result.build();
    }

    /** 响应缺字段、主体不符或集合截断时拒绝推荐，不能降级成未设置屏蔽。 */
    public static Snapshot snapshot(PersonalIdentity p,PreferenceSnapshot s) {
        if(!s.getOwner().equals(owner(p)) || !s.hasTotal() || s.getTotal()!=s.getRulesCount() || !s.hasVersion()) throw invalid();
        return new Snapshot(s.getUserId(),s.getVersion(),s.getWritable(),s.getMeasure(),s.getSessions(),
                s.getRulesList().stream().map(r->{
                    if(!r.hasPermille()) throw invalid();
                    return new Rule(uuid(r.getRuleId()),Kind.valueOf(r.getKind()),r.getTarget(),r.getPermille(),
                            r.hasExpiresMs()?r.getExpiresMs():null,r.getVersion());
                }).toList());
    }

    /** 传递已由交付服务解析的目标，保留可选字段的缺失语义。 */
    public static PreferenceRequest request(PersonalIdentity p,Change c) {
        var req=PreferenceRequest.newBuilder().setOwner(owner(p)).setCommandId(c.commandId().toString())
                .setExpectedVersion(c.expectedVersion()).setKind(c.kind().name());
        if(c.ruleId()!=null) req.setRuleId(c.ruleId().toString());
        if(c.deliveryId()!=null) req.setDeliveryId(c.deliveryId().toString()).setItemId(c.itemId());
        if(c.category()!=null) req.setCategory(c.category());
        return req.build();
    }

    /** 初次版本零也必须由客户端明确提供。 */
    public static Change change(PreferenceRequest r) {
        if(!r.hasExpectedVersion()) throw invalid();
        return new Change(uuid(r.getCommandId()),r.getExpectedVersion(),Kind.valueOf(r.getKind()),
                r.hasDeliveryId()?uuid(r.getDeliveryId()):null,r.hasItemId()?r.getItemId():null,
                r.hasCategory()?r.getCategory():null,r.hasRuleId()?uuid(r.getRuleId()):null);
    }

    /** 编码已提交结果。 */
    public static PreferenceResult result(PersonalScope p,Receipt r) {
        return PreferenceResult.newBuilder().setOwner(p).setCommandId(r.commandId().toString()).setIntent(r.intent())
                .setRuleId(r.ruleId().toString()).setVersion(r.version()).setKind(r.kind().name()).build();
    }

    /** 回执只能与当前主体和原号配对。 */
    public static Receipt receipt(PersonalIdentity p,UUID id,PreferenceResult r) {
        if(!owner(p).equals(r.getOwner()) || !id.equals(uuid(r.getCommandId()))) throw invalid();
        return new Receipt(id,r.getIntent(),Kind.valueOf(r.getKind()),uuid(r.getRuleId()),r.getVersion());
    }

    /** 无结果必须由权威明确返回，不能用空对象推断。 */
    public static Optional<Receipt> lookup(PersonalIdentity p,UUID id,PreferenceLookupResult r) {
        if(r.getMissing()) return Optional.empty();
        return Optional.of(receipt(p,id,r.getReceipt()));
    }

    private static IllegalArgumentException invalid() { return new IllegalArgumentException("本人偏好响应不完整"); }
}
