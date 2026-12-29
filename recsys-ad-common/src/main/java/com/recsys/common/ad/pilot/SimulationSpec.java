package com.recsys.common.ad.pilot;

import com.recsys.common.ad.pilot.CampaignBook.*;
import com.recsys.common.error.*;
import java.util.*;

/** 投放模拟的冻结契约。管理端只读元数据与聚合值，单条轨迹仅进入独立离线库。 */
public final class SimulationSpec {
    private SimulationSpec() {}
    public static final String AUCTION="CPC_GSP_FEED_V1";
    public enum Frame { CENSUS, SAMPLED, WINNERS_ONLY, UNKNOWN }
    public enum Action { START, CANCEL }
    public enum State { QUEUED, RUNNING, SUCCEEDED, FAILED, CANCELLED, EXPIRED, REVOKED }
    public record Baseline(String daily,String bid,int cap,long opportunities,long wins,long reach,long clicks,
                           long conversions,String spend) {}
    public record Manifest(UUID id,String scope,UUID sourceId,long advertiserId,long version,long campaignId,
                           long groupId,long adId,long adVersion,Long audienceId,Objective objective,
                           String audience,String features,String calibration,String model,String auction,
                           Frame frame,long fromMs,long untilMs,long expiresMs,long floorMicros,long incrementMicros,
                           int sampleBps,Baseline holdout) {}
    /** 时间相同的轨迹按冻结序号排序。unit 仅为本份样本内的匿名簇号，不得跨快照关联。 */
    public record Opportunity(long atMs,long unit,int segment,Integer inclusionPpm,boolean eligible,
                              int organicCount,int duplicatePosition,Integer clickPpm,Integer conversionPpm,
                              int qualityPpm,int relevancePpm,long rivalRankMicros,boolean fallback) {}
    public record Snapshot(Manifest manifest,List<Opportunity> rows) {
        public Snapshot { rows=List.copyOf(rows); }
    }
    public record Scenario(UUID snapshotId,long version,long campaignId,long groupId,long adId,Objective objective,
                           String audience,long fromMs,long untilMs,String daily,String bid,int cap,long seed) {}
    public record Command(Action action,UUID runId,Scenario scenario) {}
    public record Policy(UUID bookId,long campaignRevision,long groupRevision,long advertiserLimit,
                         long campaignLimit,long groupLimit,long startMs,long endMs,int startHour,int endHour) {}
    public record Frozen(Scenario scenario,Policy policy,String snapshotSha) {}
    public record Range(long lower,long median,long upper) {}
    public record Intervals(String method,int repetitions,Range wins,Range reach,Range clicks,Range conversions,
                            Range spendMicros) {}
    public record Forecast(long opportunities,long eligible,long wins,long reach,long clicks,long conversions,
                           long spendMicros,long capped,long paced,long duplicate,long unavailable,
                           double expectedClicks,double expectedConversions) {}
    public record Comparison(long historicalOpportunities,long historicalWins,long historicalReach,long historicalClicks,
                             long historicalConversions,long historicalSpendMicros,long winsError,long reachError,
                             long clicksError,long conversionsError,long spendErrorMicros) {}
    public record Report(String mode,String snapshotSha,long calculatedDailyMicros,int sourceRows,int sampleRows,
                         int sampledUnits,int strata,int fallbacks,int missingModels,long validUntil,
                         List<String> limitations,Forecast forecast,Intervals intervals,Comparison comparison) {
        public Report { limitations=List.copyOf(limitations); }
    }
    public record Run(UUID id,State state,boolean expired,int attempt,long createdMs,long updatedMs,String reason,
                      Manifest manifest,Frozen input,Report result) {}
    public record Receipt(UUID commandId,Action action,UUID runId,State state) {}
    public record Page<T>(List<T> items,Long nextCursor) {}

    private static void require(boolean ok) {
        if(!ok) throw new PublicErrorException(ErrorCode.BAD_REQUEST);
    }
    private static boolean digest(String s) {return s!=null && s.matches("[a-f0-9]{64}");}

    /** 快照标识覆盖实际版本、时区固定的时窗和历史基线，拒绝未冻结算法。 */
    public static void verify(Manifest m) {
        require(m!=null && m.id()!=null && m.scope()!=null && m.scope().matches("[A-Za-z0-9_-]{1,48}")
                && m.sourceId()!=null && m.advertiserId()>0 && m.version()>0 && m.campaignId()>0 && m.groupId()>0
                && m.adId()>0 && m.adVersion()>0 && (m.audienceId()==null || m.audienceId()>0)
                && m.objective()!=null && m.frame()!=null && AUCTION.equals(m.auction())
                && digest(m.audience()) && digest(m.features()) && digest(m.calibration()) && digest(m.model())
                && m.fromMs()>0 && m.untilMs()>m.fromMs() && m.untilMs()-m.fromMs()<=31L*86400000
                && m.expiresMs()>m.untilMs() && m.expiresMs()<=253402300799000L
                && m.sampleBps()>=500 && m.sampleBps()<=10000
                && m.floorMicros()>=1 && m.floorMicros()<=1000000000000L
                && m.incrementMicros()>=0 && m.incrementMicros()<=1000000000000L);
        var b=m.holdout();
        if(b!=null) {
            verifyMoney(b.daily(),b.bid(),b.cap());
            require(b.opportunities()>0 && b.opportunities()<=1000000000L && b.wins()>=0 && b.wins()<=b.opportunities()
                    && b.reach()>=0 && b.reach()<=b.wins() && b.clicks()>=0 && b.clicks()<=b.wins()
                    && b.conversions()>=0 && b.conversions()<=b.clicks());
            CampaignBook.micros(b.spend());
        }
    }

    private static void verifyMoney(String daily,String bid,int cap) {
        long offer=CampaignBook.micros(bid);
        require(CampaignBook.micros(daily)<=1_000_000_000_000L && offer>0 && offer<=1_000_000_000_000L
                && cap>0 && cap<=100);
    }

    /** 场景只允许改变测试预算、出价、频控和种子，不能替换冻结输入或扩展窗口。 */
    public static void verify(Manifest m,Scenario s) {
        verify(m);
        require(s!=null && m.id().equals(s.snapshotId()) && m.version()==s.version() && m.campaignId()==s.campaignId()
                && m.groupId()==s.groupId() && m.adId()==s.adId() && m.objective()==s.objective()
                && m.audience().equals(s.audience()) && m.fromMs()==s.fromMs() && m.untilMs()==s.untilMs()
                && s.seed()>=0 && s.seed()<=9007199254740991L);
        verifyMoney(s.daily(),s.bid(),s.cap());
    }

    /** 只冻结一个已生效的 CPC 绑定。模拟过程不连接投放库，也不读取实时频控。 */
    public static Policy policy(Manifest m,CampaignBook book) {
        verify(m);
        book.verify();
        require(book.advertiserActive() && book.advertiserId()==m.advertiserId()
                && book.scope().equals(m.scope()) && book.sourceId().equals(m.sourceId()) && book.version()==m.version());
        var campaign=book.campaigns().stream().filter(c->c.id()==m.campaignId()).findFirst().orElse(null);
        var group=book.groups().stream().filter(g->g.id()==m.groupId()).findFirst().orElse(null);
        require(campaign!=null && group!=null && group.campaignId()==campaign.id()
                && campaign.state()==CampaignBook.State.ACTIVE && group.state()==CampaignBook.State.ACTIVE
                && group.bidType()==Charge.CPC && Objects.equals(group.audienceId(),m.audienceId())
                && campaign.objective()==m.objective() && "Asia/Shanghai".equals(campaign.timeZone())
                && book.bindings().stream().anyMatch(b->b.groupId()==group.id() && b.adId()==m.adId()
                    && b.adVersion()==m.adVersion()));
        return new Policy(book.commandId(),campaign.revision(),group.revision(),CampaignBook.micros(book.advertiserDaily()),
                CampaignBook.micros(campaign.daily()),CampaignBook.micros(group.daily()==null?campaign.daily():group.daily()),
                campaign.startMs(),campaign.endMs(),group.startHour(),group.endHour());
    }
}
