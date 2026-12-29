package com.recsys.common.ad.pilot;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;

import java.math.BigDecimal;
import java.util.*;

/** 隔离计划全量版本。源端和投放端均核实父子关系、广告归属与金额上限。 */
public record CampaignBook(String scope,UUID sourceId,long advertiserId,long version,UUID commandId,
                           long advertiserVersion,String advertiserDaily,boolean advertiserActive,
                           List<Campaign> campaigns,List<Group> groups,List<Binding> bindings) {
    public static final int MAX_ROWS=1000;
    public enum State { DRAFT, ACTIVE, PAUSED, ARCHIVED }
    public enum Kind { CAMPAIGN, GROUP, AD }
    public enum Action { CREATE, EDIT, ACTIVATE, PAUSE, ARCHIVE, BIND }
    public enum Charge { CPM, CPC, CPA }
    public enum Objective { AWARENESS, TRAFFIC, PURCHASE }
    public enum Phase { PENDING, EFFECTIVE }
    public record Campaign(long id,String name,Objective objective,long startMs,long endMs,String timeZone,
                           String daily,State state,long revision) {}
    public record Group(long id,long campaignId,String name,Long audienceId,Charge bidType,int startHour,
                        int endHour,String daily,State state,long revision) {}
    public record Binding(long adId,long groupId,long itemId,long adVersion,long revision) {}
    public record Change(String name,Objective objective,Long startMs,Long endMs,String timeZone,String daily,
                         Long audienceId,Charge bidType,Integer startHour,Integer endHour) {}
    public record Request(Action action,Kind kind,long resourceRef,Long parentRef,long expectedVersion,
                          Long expectedParentVersion,Long expectedAdVersion,Change changes) {}
    public record Receipt(UUID commandId,long advertiserId,Kind kind,long resourceRef,long revision,long version,
                          String digest,Phase phase) {}
    public record PublisherMessage(String scope,UUID sourceId,long advertiserId,long version,UUID commandId,
                                   String digest,byte[] snapshot) {}
    public record Confirmation(long advertiserId,long version,UUID commandId,String digest) {}
    public interface Publisher {
        /** 投放端只接受上一完整版本的直接后继，原号重试必须返回同一确认。 */
        Confirmation publish(PublisherMessage msg);
    }
    public record Effective(Campaign campaign,Group group,Binding binding,long accountLimit,long campaignLimit,
                            long groupLimit) {}
    public record View<T>(T item,boolean effective,List<String> restrictions,List<Action> allowedActions) {}
    public record Page<T>(List<View<T>> items,Long nextCursor,long version,Phase phase) {}

    public CampaignBook {
        campaigns=List.copyOf(campaigns);
        groups=List.copyOf(groups);
        bindings=List.copyOf(bindings);
    }

    /** 单一层级内编号唯一，所有父级都须在当前广告主的同一快照内。 */
    public void verify() {
        valid(scope!=null && scope.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}") && advertiserId>0 && sourceId!=null
                && version>0 && commandId!=null && advertiserVersion>=0 && micros(advertiserDaily)>=0
                && campaigns.size()<=MAX_ROWS && groups.size()<=MAX_ROWS && bindings.size()<=MAX_ROWS);
        long prev=0;
        var parents=new HashMap<Long,Campaign>();
        for(var c:campaigns) {
            valid(c.id()>prev && name(c.name()) && c.objective()!=null && c.state()!=null && c.revision()>0
                    && c.startMs()>0 && c.endMs()>c.startMs() && c.endMs()<=253402300799999L
                    && "Asia/Shanghai".equals(c.timeZone()) && micros(c.daily())>0);
            prev=c.id();
            parents.put(prev,c);
        }
        prev=0;
        var children=new HashSet<Long>();
        for(var g:groups) {
            Campaign c=parents.get(g.campaignId());
            valid(g.id()>prev && c!=null && name(g.name()) && (g.audienceId()==null || g.audienceId()>0)
                    && g.bidType()!=null && g.state()!=null && g.revision()>0
                    && g.startHour()>=0 && g.endHour()<=24 && g.startHour()<g.endHour()
                    && (g.daily()==null || micros(g.daily())>0));
            prev=g.id();
            children.add(prev);
        }
        prev=0;
        for(var b:bindings) {
            valid(b.adId()>prev && b.itemId()>0 && b.adVersion()>0 && b.revision()>0 && children.contains(b.groupId()));
            prev=b.adId();
        }
    }

    /** 仅授权名册中显式绑定的广告具备判定资格，未迁移广告不跨路径兜底。 */
    public Optional<Effective> effective(long adId,Charge charge,Long audience,long now,int hour) {
        if(!advertiserActive) return Optional.empty();
        Binding b=bindings.stream().filter(x->x.adId()==adId).findFirst().orElse(null);
        if(b==null) return Optional.empty();
        Group g=groups.stream().filter(x->x.id()==b.groupId()).findFirst().orElseThrow();
        Campaign c=campaigns.stream().filter(x->x.id()==g.campaignId()).findFirst().orElseThrow();
        if(c.state()!=State.ACTIVE || g.state()!=State.ACTIVE || now<c.startMs() || now>=c.endMs()
                || hour<g.startHour() || hour>=g.endHour() || charge!=g.bidType()
                || g.audienceId()!=null && !g.audienceId().equals(audience)) return Optional.empty();
        return Optional.of(new Effective(c,g,b,micros(advertiserDaily),micros(c.daily()),
                g.daily()==null?micros(c.daily()):micros(g.daily())));
    }

    /** 日限额固定 CNY 六位，零上限代表无可用额度。 */
    public static long micros(String v) {
        valid(v!=null && v.matches("(?:0|[1-9][0-9]{0,9})(?:\\.[0-9]{1,6})?"));
        long n=new BigDecimal(v).movePointRight(6).longValueExact();
        valid(n<=9_000_000_000_000_000L);
        return n;
    }

    private static boolean name(String v) {
        return v!=null && !v.isBlank() && v.length()<=80 && v.equals(v.strip()) && v.chars().noneMatch(Character::isISOControl);
    }
    private static void valid(boolean ok) {if(!ok)throw new PublicErrorException(ErrorCode.BAD_REQUEST);}
}
