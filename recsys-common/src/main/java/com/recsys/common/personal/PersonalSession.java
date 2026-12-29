package com.recsys.common.personal;

import java.util.List;
import java.util.UUID;

/** 受权会话协议。短期兴趣不写长期特征，策略版本同时约束事件窗口、保留数和评分。 */
public final class PersonalSession {
    private PersonalSession() {}
    public static final String VERSION="session-v1";
    public static final long IDLE_MS=300_000;
    public static final long MAX_MS=1_800_000;
    public static final long LATE_MS=120_000;
    public static final int K=20;
    public static final int CAP=200;
    public static final int HALF_LIFE_MS=120_000;
    public static final double MAX_GAIN=0.15;
    public enum Kind { CLICK, DWELL, PLAY }
    public enum Action { OPEN, CLOSE }
    public record Owner(PersonalIdentity person,UUID sessionRef) {
        public Owner {
            if(person==null || sessionRef==null || PersonalIdentity.NO_DEVICE.equals(person.device())) throw invalid();
        }
    }
    /** 服务间按当前用户授权核对会话。查新会话权限时不传目标，受理事件时须传完整三元组。 */
    public record Target(PersonalIdentity person,UUID sessionRef,UUID deliveryId,Long itemId) {
        public Target {
            if(person==null || PersonalIdentity.NO_DEVICE.equals(person.device())
                    || (sessionRef==null)!=(deliveryId==null) || (deliveryId==null)!=(itemId==null)
                    || itemId!=null && itemId<=0) throw invalid();
        }
        public static Target access(PersonalIdentity p) { return new Target(p,null,null,null); }
    }
    /** 由引擎核验授权及交付后的最小凭据，类目只在已验签的内部通道中使用。 */
    public record Permit(Target target,long userId,String traffic,UUID exposureId,String categoryKey,
                         Long issuedMs,Long expiresMs) {
        public Permit {
            if(target==null || userId<1 || !(PersonalStreams.ISOLATED.equals(traffic) || PersonalStreams.VERIFIED.equals(traffic))
                    || (target.itemId()==null)!=(exposureId==null) || (issuedMs==null)!=(expiresMs==null)
                    || (issuedMs==null)!=(exposureId==null) || issuedMs!=null && (issuedMs<1 || expiresMs<=issuedMs)
                    || categoryKey!=null && !categoryKey.matches("[a-f0-9]{64}")) throw invalid();
        }
    }
    /** 每件物品最多一份信号，停留取累计值，播放取已达进度。 */
    public record Point(String item,String category,long occurredMs,boolean clicked,int dwellMs,int playMs) {
        public Point {
            if(item==null || !item.matches("[1-9][0-9]{0,18}") || category!=null && !category.matches("[a-f0-9]{64}")
                    || occurredMs<=0 || dwellMs<0 || dwellMs>60_000 || playMs<0 || playMs>60_000
                    || !clicked && dwellMs==0 && playMs==0) throw invalid();
        }
    }
    /** 按代次发送完整的最近 K 个不同物品，乱序投递时仅可接受更高代次。 */
    public record Snapshot(String policy,String traffic,UUID sessionRef,long generation,long openedAt,long expiresAt,
                           long hardExpiresAt,boolean active,List<Point> recent) {
        public Snapshot {
            recent=List.copyOf(recent);
            if(!VERSION.equals(policy) || !(PersonalStreams.ISOLATED.equals(traffic) || PersonalStreams.VERIFIED.equals(traffic))
                    || sessionRef==null || generation<1 || generation>CAP+2 || openedAt<=0
                    || hardExpiresAt-openedAt!=MAX_MS || expiresAt>hardExpiresAt || expiresAt<openedAt
                    || recent.size()>K || recent.stream().map(Point::item).distinct().count()!=recent.size()
                    || !active && !recent.isEmpty() || recent.stream().anyMatch(p->p.occurredMs()<openedAt || p.occurredMs()>=expiresAt))
                throw invalid();
        }
        @Override public String toString() { return "SessionSnapshot[v="+generation+",active="+active+"]"; }
    }
    /** 服务端权威代次和 Redis 对齐时才可以带回短期兴趣。 */
    public record Context(Owner owner,long userId,Snapshot snapshot,boolean synchronizedView) {
        public Context {
            if(owner==null || userId<=0 || snapshot==null || !owner.sessionRef().equals(snapshot.sessionRef())
                    || !synchronizedView && !snapshot.recent().isEmpty()) throw invalid();
        }
    }
    /** Redis 键按范围和流量类型隔离，过期按绝对时间，恢复旧事件不能延长寿命。 */
    public static String key(String scope,String traffic,UUID id) {
        return PersonalStreams.topic(PersonalStreams.SESSION,traffic,scope)+":{"+id+"}";
    }
    public static String category(String name) {
        return name==null || name.isBlank()?null:PersonalIdentity.reference("session-category",name);
    }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("会话绑定或投影不完整"); }
}
