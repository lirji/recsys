package com.recsys.ad.trade;

import com.recsys.common.ad.pilot.CampaignBook.Charge;
import com.recsys.common.ad.pilot.PilotConversions.*;
import com.recsys.common.ad.pilot.PilotDelivery.Delivery;
import com.recsys.common.ad.pilot.PilotDelivery.Kind;
import com.recsys.common.error.PublicErrorException;
import org.junit.jupiter.api.*;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;

import java.util.*;
import java.util.concurrent.*;

import static com.recsys.ad.trade.PilotStore.digest;
import static org.junit.jupiter.api.Assertions.*;

/** 合成订单与真实事务，故障发生在业务受理和原资格计费的不同提交边界。 */
@Testcontainers
class ConversionInboxPostgresTest {
    @Container static final PostgreSQLContainer<?> DB=new PostgreSQLContainer<>("postgres:16-alpine");
    @BeforeAll static void install() throws Exception {DeliveryLab.install(DB,"ad-pilot/V003__conversion.sql");}

    DeliveryLab d;
    ConversionAttributionService inbox;
    Client peer;
    Delivery view;
    long now;

    @BeforeEach void setup() throws Exception {
        d=new DeliveryLab(DB,Charge.CPA,false,10);
        inbox=new ConversionAttributionService(d.settlement,d.assignments);
        peer=grant("partner",7);
        view=d.issue(UUID.randomUUID());
        now=d.f.time.addAndGet(1500);
    }

    Client grant(String source,long owner) {
        d.f.jdbc.update("""
            INSERT INTO ad_pilot_v1.partner(scope,source,organization,advertiser_id,certificate_sha,objective,
             approval,accepting,reading,independent) VALUES(?,?,'lab',?,?,'PURCHASE','approved',true,true,false)
            """,d.f.scope,source,owner,digest(source));
        return new Client(source,"lab",owner,digest(source));
    }
    Request request(String order,String line,String subject,String amount,UUID proof) {
        return new Request(digest(order),line==null?null:digest(line),subject,"PURCHASE",now,amount,"CNY",proof,null,null);
    }
    Request line(String line) {return request("order",line,d.user.subject(),"999",view.qualificationRef());}


    @Test void concurrentAliasesAndLinesAreBoundToOneCpaAndTheOriginalPrice() throws Exception {
        assertTrue(d.receive(view,Kind.VISIBLE).accepted());
        var other=grant("other",7);
        var first=UUID.randomUUID();
        try(var pool=Executors.newFixedThreadPool(5)) {
            var results=new ArrayList<Future<Receipt>>();
            for(int i=0;i<10;i++) {
                var id=i<3?first:UUID.randomUUID();
                var client=i>6?other:peer;
                results.add(pool.submit(()->inbox.receive(client,id,line("L1"))));
            }
            for(var future:results) assertEquals("CHARGED",future.get(15,TimeUnit.SECONDS).settlement());
        }
        assertEquals(8,d.count("ad_pilot_v1.conversion_inbox"));
        assertEquals(1,d.count("ad_pilot_v1.effect"));
        assertEquals("DUPLICATE",inbox.receive(peer,UUID.randomUUID(),line("L1")).acceptance());
        assertEquals("ALREADY_CHARGED",inbox.receive(peer,UUID.randomUUID(),line("L2")).settlement());
        assertEquals(2,d.count("ad_pilot_v1.effect"));
        assertEquals(2,d.count("finance_v1.journal"));
        assertEquals("98.000000",d.f.balance().posted());
        assertThrows(PublicErrorException.class,()->inbox.receive(peer,first,line("L3")));
        assertThrows(PublicErrorException.class,()->inbox.receive(peer,UUID.randomUUID(),
                request("order","L1",d.user.subject(),"1",view.qualificationRef())));
        assertEquals(2,d.count("ad_pilot_v1.effect"));
        var page=inbox.list(7,null,now-1000,now+1000,1);
        assertNotNull(page.nextCursor());
        assertEquals(1,inbox.list(7,page.nextCursor(),now-1000,now+1000,1).items().size());
        View redacted=page.items().getFirst();
        assertEquals(redacted,inbox.detail(7,redacted.id()));
        assertThrows(PublicErrorException.class,()->inbox.detail(8,redacted.id()));
        assertFalse(redacted.toString().contains(d.user.subject()));
        assertFalse(redacted.toString().contains(view.qualificationRef().toString()));
        assertFalse(redacted.toString().contains("partner"));
    }

    @Test void visibleAfterPurchaseOutOfOrderAdjustmentAndStopStillReconcile() {
        var id=UUID.randomUUID();
        var change=UUID.randomUUID();
        var adjustment=new Request(digest("order"),null,d.user.subject(),"PURCHASE",now,"0","CNY",null,id,Adjustment.CANCEL);
        assertEquals("PENDING",inbox.receive(peer,change,adjustment).attribution());
        assertEquals("PENDING",inbox.receive(peer,id,line(null)).attribution());
        assertEquals("100.000000",d.f.balance().posted());
        d.f.jdbc.update("UPDATE ad_pilot_v1.partner SET accepting=false WHERE scope=?",d.f.scope);
        assertThrows(PublicErrorException.class,()->inbox.receive(peer,UUID.randomUUID(),line("new")));
        assertTrue(d.receive(view,Kind.VISIBLE).accepted());
        d.f.time.addAndGet(501);
        assertEquals(1,inbox.drain(10));
        assertEquals("CHARGED",inbox.query(peer,id).settlement());
        d.f.time.addAndGet(501);
        assertEquals(1,inbox.drain(10));
        assertEquals("ADJUSTED",inbox.query(peer,change).attribution());
        assertEquals("REVIEW",inbox.receive(peer,change,adjustment).settlement());
        assertEquals("98.000000",d.f.balance().posted());
        assertEquals(2,d.count("finance_v1.journal"));
        assertEquals(0,inbox.drain(10));
    }

    @Test void noTouchProofMismatchAndLateEventsNeverBorrowCurrentAd() {
        var no=request("unseen",null,d.user.subject(),"0.01",null);
        var id=UUID.randomUUID();
        var absent=inbox.receive(peer,id,no);
        assertEquals("NO_TOUCH",absent.attribution());
        assertEquals("NONE",absent.settlement());
        var foreign=grant("foreign",8);
        assertThrows(PublicErrorException.class,()->inbox.receive(foreign,UUID.randomUUID(),line(null)));
        assertThrows(PublicErrorException.class,()->inbox.query(foreign,id));
        assertThrows(PublicErrorException.class,()->inbox.receive(peer,UUID.randomUUID(),
                request("order",null,digest("unknown"),"1",view.qualificationRef())));
        assertThrows(PublicErrorException.class,()->inbox.query(new Client("partner","lab",7,digest("wrong")),id));
        assertThrows(PublicErrorException.class,()->inbox.query(new Client("partner","other",7,digest("partner")),id));
        assertThrows(PublicErrorException.class,()->inbox.receive(peer,UUID.randomUUID(),
                request("order",null,d.user.subject(),"1.0000001",null)));
        assertThrows(PublicErrorException.class,()->inbox.observe(peer,UUID.randomUUID(),
                new Outcome(d.trial,d.user.subject(),"PURCHASE",false,null,now,digest("negative"))));
        assertTrue(d.receive(view,Kind.VISIBLE).accepted());
        d.f.time.set(view.expiresMs());
        assertEquals("LATE",inbox.receive(peer,UUID.randomUUID(),line(null)).attribution());
        assertEquals("100.000000",d.f.balance().available());
        assertEquals(1,d.count("finance_v1.journal"));
        var missing=UUID.randomUUID();
        var fake=request("missing",null,d.user.subject(),"1",UUID.randomUUID());
        assertEquals("PENDING",inbox.receive(peer,missing,fake).attribution());
        d.f.time.addAndGet(300001);
        assertEquals(1,inbox.drain(5));
        assertEquals("LATE",inbox.query(peer,missing).attribution());
    }

    @Test void acceptedFactSurvivesFailedChargeAndCanonicalRetrySettlesExactlyOnce() {
        var id=UUID.randomUUID();
        assertTrue(d.receive(view,Kind.VISIBLE).accepted());
        d.f.jdbc.execute("ALTER TABLE ad_pilot_v1.outbox ADD CONSTRAINT block_charge CHECK(scope<>'"+d.f.scope+"' OR kind<>'CHARGE') NOT VALID");
        try {
            assertEquals("WAITING",inbox.receive(peer,id,line(null)).settlement());
            assertEquals(1,d.count("ad_pilot_v1.effect"));
            assertEquals("WAITING",inbox.query(peer,id).settlement());
            assertEquals("2.000000",d.f.balance().held());
            assertEquals(1,d.count("finance_v1.journal"));
        } finally {d.f.jdbc.execute("ALTER TABLE ad_pilot_v1.outbox DROP CONSTRAINT block_charge");}
        var restarted=new ConversionAttributionService(d.settlement,d.assignments);
        assertEquals("CHARGED",restarted.receive(peer,id,line(null)).settlement());
        assertEquals(0,restarted.drain(10));
        assertEquals(2,d.count("finance_v1.journal"));
        assertEquals("0.000000",d.f.balance().held());
    }
}
