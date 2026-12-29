package com.recsys.ad.trade;

import com.recsys.ad.*;
import com.recsys.ad.persistence.mapper.addb.TrialMapper;
import com.recsys.common.ad.*;
import com.recsys.common.ad.pilot.CampaignBook.Charge;
import com.recsys.common.ad.pilot.CampaignBook.State;
import com.recsys.common.ad.pilot.PilotDelivery.*;
import com.recsys.common.personal.PersonalIdentity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static com.recsys.ad.trade.PilotStore.digest;

/** 使用可控报价隔离交易不变量，保留真实混排、账户与目录版本。 */
final class DeliveryLab {
    final PilotFixture f;
    final CampaignPilotFixture c;
    final PilotSettlement settlement;
    final PilotDeliveryService engine;
    final PersonalIdentity user;
    final String source=digest("app"),trial=UUID.randomUUID().toString(),model=digest("model");
    final Charge charge;
    final AtomicInteger auctions=new AtomicInteger();
    final Request request=new Request("flow-v1","FEED",3,UUID.randomUUID());
    final TrialAssignmentService assignments;
    final AdProperties props=new AdProperties();
    Context context;
    String modelDigest=model;
    boolean missingScore;

    static void install(PostgreSQLContainer<?> db,String... files) throws Exception {
        var scripts=new ArrayList<>(List.of("ad-pilot/V001__campaign.sql","ad-pilot/V002__qualification.sql","ad-trial/V001__assignment.sql"));
        scripts.addAll(List.of(files));
        PilotFixture.install(db,scripts.toArray(String[]::new));
        CampaignPilotFixture.catalog(new JdbcTemplate(new DriverManagerDataSource(db.getJdbcUrl(),db.getUsername(),db.getPassword())));
    }

    DeliveryLab(PostgreSQLContainer<?> db,Charge charge,boolean experiment,int cap) throws Exception {
        this.charge=charge;
        f=new PilotFixture(db);
        c=new CampaignPilotFixture(f);
        c.ad(3,true,charge);
        c.books.publish(c.message(1,charge,State.ACTIVE,"50","50","20"));
        f.topUp("100");
        user=person(digest("member"));
        context=new Context(List.of(91L,92L,93L),f.time.get()+10000000);
        f.jdbc.update("""
                INSERT INTO ad_pilot_v1.placement(scope,source,placement,approval,traffic,charge,keyword,floor_micros,
                    per_ad,per_owner,trial,trial_owner,issuing,receiving)
                VALUES(?,?,'flow-v1','test','ISOLATED',?,'movie',1000,?,?,?,?,true,true)
                """,f.scope,source,charge.name(),cap,cap,experiment?trial:null,experiment?f.advertiser:null);
        settlement=new PilotSettlement(f.store,c.books,f.time::get);
        assignments=new TrialAssignmentService(f.store);
        engine=new PilotDeliveryService(settlement,new AdMixer(props),this::quotes,assignments);
        if(experiment) {
            long now=f.ledger.sql.now();
            f.jdbc.update("""
                INSERT INTO ad_trial_v1.policy(scope,trial,source,advertiser_id,objective,outcome_source,approval,traffic,
                 salt,model_sha,start_ms,end_ms,horizon_ms,treatment_bps,validation_bps,tolerance_bps,minimum_arm,
                 admission,observation,review)
                VALUES(?,?,?,7,'purchase','independent','test','ISOLATED',?,?,?,?,86400000,5000,5000,1000,3,true,true,true)
                """,f.scope,trial,source,digest("salt"),model,now-10000,now+300000);
        }
    }

    private List<PilotAuction.Quote> quotes(long userId,String keyword,Charge mode,long floor,boolean experiment) {
        auctions.incrementAndGet();
        var ad=new SponsoredAd(18,42,7,13,"title",AdChannel.KW_EXACT,5,1,1,.6,.6,18,99,1,0,mode.name());
        return List.of(new PilotAuction.Quote(ad,new BigDecimal("2.000000"),digest("basis"),
                experiment?modelDigest:null,missingScore?null:22000));
    }

    PersonalIdentity person(String subject) {
        var p=new PersonalIdentity(f.scope,subject,source,digest("device"));
        f.jdbc.update("""
                INSERT INTO ad_pilot_v1.member(scope,source,subject,user_id,approval,active)
                VALUES(?,?,?,?, 'test',true)
                """,f.scope,source,subject,Long.parseUnsignedLong(subject.substring(0,12),16)+1);
        return p;
    }

    PersonalIdentity arm(boolean treatment) {
        var p=f.store.sessions.getMapper(TrialMapper.class).policy(f.scope,trial);
        for(int i=0;i<10000;i++) {
            String subject=digest("test:"+i);
            if((TrialAssignmentService.draw(p,"assignment",subject)<5000)==treatment) return person(subject);
        }
        throw new AssertionError();
    }

    Delivery issue(UUID id) {return engine.issue(user,id,request,context);}
    Receipt receive(Delivery view,Kind kind) {
        return engine.receive(user,UUID.randomUUID(),proof(view,kind));
    }

    ReceiptRequest proof(Delivery view,Kind kind) {
        return new ReceiptRequest(view.qualificationRef(),kind,2,kind==Kind.VISIBLE?5000:0,kind==Kind.VISIBLE?1000:0,false);
    }

    int count(String table) {
        return f.jdbc.queryForObject("SELECT count(*) FROM "+table+" WHERE scope=?",Integer.class,f.scope);
    }
}
