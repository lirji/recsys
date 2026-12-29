package com.recsys.advertiser.catalog;

import com.recsys.common.ad.pilot.CampaignBook.*;
import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;

import java.util.List;
import java.util.Objects;

import static com.recsys.common.ad.pilot.CampaignBook.Action.*;

/** 只改变目标资源。父暂停和时窗等约束在签发时取交集，不批量改写子状态。 */
final class CampaignRules {
    private CampaignRules() {}

    static void input(boolean ok) {if(!ok) throw new PublicErrorException(ErrorCode.BAD_REQUEST);}
    static void match(boolean ok) {if(!ok) throw new PublicErrorException(ErrorCode.CONFLICT);}
    static void permit(boolean ok) {if(!ok) throw new PublicErrorException(ErrorCode.FORBIDDEN);}

    static List<Action> allowed(State state) {
        return switch(state) {
            case DRAFT,PAUSED -> List.of(EDIT,ACTIVATE,ARCHIVE);
            case ACTIVE -> List.of(PAUSE);
            case ARCHIVED -> List.of();
        };
    }

    static State state(Request r,State state,long revision) {
        match(r.expectedVersion()==revision);
        if(state==null) {
            match(r.action()==CREATE);
            return State.DRAFT;
        }
        match(allowed(state).contains(r.action()));
        return switch(r.action()) {
            case PAUSE -> State.PAUSED;
            case ACTIVATE -> State.ACTIVE;
            case ARCHIVE -> State.ARCHIVED;
            case EDIT -> state;
            default -> throw new PublicErrorException(ErrorCode.CONFLICT);
        };
    }

    static void validate(Request r) {
        input(r!=null && r.kind()!=null && r.action()!=null && r.resourceRef()>0 && r.expectedVersion()>=0
                && r.expectedVersion()<Long.MAX_VALUE && (r.action()==CREATE || r.action()==BIND || r.expectedVersion()>0));
        input((r.action()==CREATE || r.action()==EDIT)==(r.changes()!=null));
        input((r.kind()==Kind.AD)==(r.action()==BIND) && (r.kind()==Kind.AD)==(r.expectedAdVersion()!=null));
        if(r.kind()==Kind.CAMPAIGN) input(r.parentRef()==null && r.expectedParentVersion()==null);
        else input(r.parentRef()!=null && r.parentRef()>0 && r.expectedParentVersion()!=null && r.expectedParentVersion()>0);
    }

    static Campaign plan(Request r,Campaign old) {
        var state=state(r,old==null?null:old.state(),old==null?0:old.revision());
        var c=r.changes();
        if(c==null) return new Campaign(old.id(),old.name(),old.objective(),old.startMs(),old.endMs(),old.timeZone(),
                old.daily(),state,old.revision()+1);
        input(c.audienceId()==null && c.bidType()==null && c.startHour()==null && c.endHour()==null
                && c.startMs()!=null && c.endMs()!=null);
        return new Campaign(r.resourceRef(),c.name(),c.objective(),c.startMs(),c.endMs(),c.timeZone(),c.daily(),state,r.expectedVersion()+1);
    }

    static Group group(Request r,Group old,Campaign parent) {
        match(parent.revision()==r.expectedParentVersion() && parent.state()!=State.ARCHIVED);
        match(old==null || Objects.equals(old.campaignId(),r.parentRef()));
        var state=state(r,old==null?null:old.state(),old==null?0:old.revision());
        var c=r.changes();
        if(c==null) return new Group(old.id(),old.campaignId(),old.name(),old.audienceId(),old.bidType(),
                old.startHour(),old.endHour(),old.daily(),state,old.revision()+1);
        input(c.objective()==null && c.startMs()==null && c.endMs()==null && c.timeZone()==null
                && c.startHour()!=null && c.endHour()!=null);
        return new Group(r.resourceRef(),parent.id(),c.name(),c.audienceId(),c.bidType(),c.startHour(),c.endHour(),
                c.daily(),state,r.expectedVersion()+1);
    }
}
