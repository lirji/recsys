package com.recsys.common.personal;

import com.recsys.common.behavior.LegacyBehaviorAccepted;
import java.util.UUID;

/** 受权测量和隔离演练的物理主题必须分开，且不能复用旧业务通道。 */
public final class PersonalStreams {
    public static final String PREFIX="me-v1/";
    public static final String VISIBLE="personal-visible-v1";
    public static final String SESSION="personal-session-v1";
    public static final String ISOLATED="ISOLATED";
    public static final String VERIFIED="VERIFIED_VISIBLE";

    private PersonalStreams() {}

    /** 同一个部署范围只允许选取一个流量类型。 */
    public static String traffic(boolean verified) { return verified?VERIFIED:ISOLATED; }

    /** 旧行为可靠流保留原协议，按范围分别使用独占的物理 LIVE 主题。 */
    public static String topic(String logical,String traffic,String scope) {
        if(!(LegacyBehaviorAccepted.LIVE_TOPIC.equals(logical) || VISIBLE.equals(logical) || SESSION.equals(logical))
                || !(VERIFIED.equals(traffic) || ISOLATED.equals(traffic)) || scope==null
                || !scope.matches("[A-Za-z0-9_-]{1,48}")) throw new IllegalArgumentException("本人流范围无效");
        return logical+".me-"+traffic+"-"+scope;
    }

    /** 独占前缀阻止旧入口通过任意用户号伪造本人授权来源。 */
    public static String exposure(PersonalProof proof) {
        return PREFIX+proof.traffic()+"/"+proof.person().scope()+"/"+proof.exposureId();
    }

    /** 旧实例接管积压或配错目标时拒发，不能把演练点击混进其他 LIVE 流。 */
    public static void checkLive(String topic,String exposure) {
        boolean personal=exposure!=null && exposure.startsWith(PREFIX);
        if(!personal && !topic.startsWith(LegacyBehaviorAccepted.LIVE_TOPIC+".me-")) return;
        if(personal) {
            String[] parts=exposure.substring(PREFIX.length()).split("/",-1);
            if(parts.length==3 && UUID.fromString(parts[2]).toString().equals(parts[2])
                    && topic(LegacyBehaviorAccepted.LIVE_TOPIC,parts[0],parts[1]).equals(topic)) return;
        }
        throw new IllegalArgumentException("LIVE 发送来源与目标不符");
    }
}
