package com.recsys.offline;

import com.recsys.common.ad.pilot.CampaignBook.*;
import com.recsys.common.ad.pilot.SimulationSpec.*;
import com.recsys.common.error.PublicErrorException;
import java.util.*;
import java.time.Instant;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 全概率已知的小总体，可独立手算分层权重、精确价格、同日频控和保留期误差。 */
class SimulationReplayTest {
    static final long T=Instant.parse("2025-01-01T04:00:00Z").toEpochMilli();
    static final String SHA="a".repeat(64);
    static final UUID SOURCE=UUID.randomUUID();
    static Manifest manifest(Frame frame,int sample) {
        return new Manifest(UUID.randomUUID(),"simulation",SOURCE,7,3,10,20,30,1,null,Objective.TRAFFIC,
                SHA,SHA,SHA,SHA,"CPC_GSP_FEED_V1",frame,T,T+86400001,253402300799000L,1000,10000,sample,
                new Baseline("100","5",1,120,80,40,80,80,"0.880000"));
    }
    static Opportunity row(long at,long user,Integer prob,int duplicate,Integer click,long rival) {
        return new Opportunity(at,user,(int)(user%2),prob,true,2,duplicate,click,1000000,1000000,1000000,rival,false);
    }
    static Snapshot sample(Frame frame,int size,Integer inclusion) {
        var rows=new ArrayList<Opportunity>();
        for(long time:List.of(T,T+1000,T+86400000)) for(int unit=1;unit<=40;unit++)
            rows.add(row(time,unit,inclusion,0,1000000,0));
        return new Snapshot(manifest(frame,size),rows);
    }
    static Scenario request(Manifest m,String daily,String bid) {
        return new Scenario(m.id(),3,10,20,30,Objective.TRAFFIC,SHA,m.fromMs(),m.untilMs(),daily,bid,1,47);
    }
    static Frozen frozen(Manifest m,String daily,String bid) {
        return new Frozen(request(m,daily,bid),new Policy(SOURCE,1,1,200000000,150000000,100000000,
                1,253402300799000L,0,24),SHA);
    }
    static Report replay(Snapshot snap,String daily,String bid) {
        return SimulationReplay.run(snap,frozen(snap.manifest(),daily,bid),()->true);
    }
    @Test void seededSamplingPreservesHistoriesAndRestoresKnownPopulation() {
        var source=sample(Frame.CENSUS,5000,null);
        var report=replay(source,"200","5");
        assertEquals(report,replay(source,"200","5"));
        assertEquals(100000000,report.calculatedDailyMicros());
        assertTrue(report.limitations().contains("INHERITED_BUDGET"));
        assertEquals(20,report.sampledUnits());
        assertEquals(60,report.sampleRows());
        assertEquals(2,report.strata());
        assertEquals(120,report.forecast().opportunities());
        assertEquals(40,report.forecast().capped());
        assertEquals(80,report.forecast().wins());
        assertEquals(40,report.forecast().reach());
        assertEquals(880000,report.forecast().spendMicros());
        assertEquals(80,report.forecast().expectedConversions());
        assertEquals(new Range(80,80,80),report.intervals().clicks());
        assertEquals(0,report.comparison().spendErrorMicros());
        assertEquals(0,report.comparison().winsError());
        assertEquals(0,report.comparison().reachError());
    }
    @Test void publishedInclusionAndUnknownSamplingAreNeverConflated() {
        var weighted=replay(sample(Frame.SAMPLED,5000,500000),"100","1");
        assertEquals(240,weighted.forecast().opportunities());
        assertEquals(80,weighted.forecast().reach());
        assertEquals(40,weighted.comparison().reachError());
        for(Frame type:List.of(Frame.UNKNOWN,Frame.WINNERS_ONLY,Frame.SAMPLED)) {
            var limited=replay(sample(type,5000,null),"100","1");
            assertEquals("RESTRICTED_REPLAY",limited.mode());
            assertEquals(120,limited.sampleRows());
            assertNull(limited.comparison());
        }
        var zero=replay(sample(Frame.CENSUS,10000,null),"0","1000000");
        assertEquals(0,zero.forecast().spendMicros());
        assertEquals(0,zero.forecast().wins());
        assertEquals(120,zero.forecast().paced());
        assertEquals(0,zero.comparison().spendErrorMicros());
    }
    @Test void missingInputsTiesMixAndFloorAreExplicit() {
        var m=manifest(Frame.CENSUS,10000);
        var source=new Snapshot(m,List.of(row(T,1,null,1,1000000,0),row(T,2,null,0,null,0),
                row(T,3,null,0,1000000,5000000),row(T,4,null,2,1000000,3000000)));
        var report=replay(source,"100","5");
        assertEquals(1,report.forecast().wins());
        assertEquals(1,report.forecast().duplicate());
        assertEquals(1,report.missingModels());
        assertEquals(1,report.forecast().unavailable());
        assertEquals(3010000,report.forecast().spendMicros());
        assertEquals(0,replay(source,"100","0.000001").forecast().wins());
        assertThrows(PublicErrorException.class,()->replay(source,"100","1000000.000001"));
        assertThrows(PublicErrorException.class,()->replay(source,"100","0"));
        assertThrows(PublicErrorException.class,()->replay(new Snapshot(m,List.of(row(T,1,null,0,1000001,0))),"5","5"));
        assertThrows(PublicErrorException.class,()->replay(new Snapshot(m,List.of(row(T,1,null,0,1,0),
                row(T,1,1000000,0,1,0))),"5","5"));
    }
    @Test void fenceAndVersionsAreCheckedBeforePublishing() {
        var source=sample(Frame.CENSUS,5000,null);
        var calls=new AtomicInteger();
        assertThrows(CancellationException.class,()->SimulationReplay.run(source,frozen(source.manifest(),"100","1"),
                ()->calls.incrementAndGet()<2));
        assertEquals(2,calls.get());
        assertThrows(PublicErrorException.class,()->SimulationReplay.run(source,
                frozen(manifest(Frame.CENSUS,5000),"100","1"),()->true));
    }
}
