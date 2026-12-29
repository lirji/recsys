package com.recsys.common.behavior;

import java.util.*;

/** 兼容交付协议。每次返回单独成批，不具有本人可见、训练准入或广告计费资格。 */
public record LegacyDelivery(int schemaVersion,String scope,String sourceId,String deliveryId,String eventId,long userId,
                             String scene,String bucket,long issuedMs,String experimentVersion,
                             Ranking ranking,List<Slot> slots) {
    public static final String PREFIX="ld1.";
    public static final String PATH="/internal/legacy-delivery/";
    public static final String ACCEPT="accept";
    public static final String LOOKUP="lookup";
    public static final String ENGINE="legacy-engine";
    public static final String BEHAVIOR="legacy-behavior";

    /** 只有实际参与排序的槽位才可引用这组证据。 */
    public record Ranking(String requested,String served,String reason,String artifact) {
        public Ranking {
            check(valid(requested,128) && valid(served,128) && valid(reason,256) && optional(artifact,256));
        }
    }
    public record Slot(String exposureId,long itemId,int position,boolean scored) {}
    public record Query(String scope,String sourceId,String exposureId,long userId,long itemId) {
        public Query {
            check(matches(scope,exposureId) && uuid(sourceId) && userId>0 && itemId>0);
        }
    }
    public record Proof(Query query,String bucket,String scene,long issuedMs) {
        public Proof { check(query!=null && optional(bucket,2048) && optional(scene,256) && issuedMs>0); }
    }
    public record Ack(String scope,String deliveryId,String eventId,String digest) {}

    public LegacyDelivery {
        check(schemaVersion==1 && validScope(scope) && uuid(sourceId) && uuid(deliveryId) && uuid(eventId)
                && !deliveryId.equals(eventId) && userId>0 && issuedMs>0
                && optional(scene,256) && optional(bucket,2048) && optional(experimentVersion,256)
                && slots!=null && !slots.isEmpty() && slots.size()<=1000);
        slots=List.copyOf(slots);
        var exposures=new HashSet<String>();
        for(int i=0;i<slots.size();i++) {
            var slot=slots.get(i);
            check(slot.position()==i+1 && slot.itemId()>0 && matches(scope,slot.exposureId())
                    && exposures.add(slot.exposureId()) && (!slot.scored() || ranking!=null));
        }
    }

    /** 使用独立的保留命名空间，区分尚未完成投影的真实交付与无效旧 ID。 */
    public static String exposure(String scope) {
        check(validScope(scope));
        return PREFIX+scope+"."+UUID.randomUUID();
    }
    /** 严格限定隔离范围，禁止任意字符串成为来源或路径。 */
    public static boolean validScope(String scope) {
        return scope!=null && scope.matches("[A-Za-z0-9_-]{1,48}");
    }
    /** 同时检查范围与规范 ID，不以业务参数代替授权。 */
    public static boolean matches(String scope,String id) {
        String prefix=PREFIX+scope+".";
        return validScope(scope) && id!=null && id.startsWith(prefix) && uuid(id.substring(prefix.length()));
    }

    private static boolean uuid(String id) {
        if(id==null || id.length()!=36) return false;
        try { return UUID.fromString(id).toString().equals(id); }
        catch(IllegalArgumentException invalid) { return false; }
    }
    private static boolean optional(String s,int limit) { return s==null || valid(s,limit); }
    private static boolean valid(String s,int limit) {
        return s!=null && s.length()<=limit && s.chars().noneMatch(Character::isISOControl)
                && java.nio.charset.StandardCharsets.UTF_8.newEncoder().canEncode(s);
    }
    private static void check(boolean ok) {
        if(!ok) throw new IllegalArgumentException("旧交付协议格式不合法");
    }

    /** 避免在异常日志中暴露用户与推荐列表。 */
    @Override public String toString() { return "LegacyDelivery[deliveryId="+deliveryId+",count="+slots.size()+"]"; }
}
