package com.recsys.ad.trade;

import com.recsys.common.ad.pilot.CampaignBook.Charge;
import com.recsys.common.ad.pilot.PilotDelivery.*;
import com.recsys.common.error.PublicErrorException;
import com.recsys.common.personal.PersonalIdentity;
import org.junit.jupiter.api.*;
import org.springframework.dao.DataAccessException;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static com.recsys.ad.trade.PilotStore.digest;
import static org.junit.jupiter.api.Assertions.*;

/** 真实事务验证先混排、先可见、后入账，账本和可靠事件不可分离。 */
@Testcontainers
class PilotDeliveryPostgresTest {
    @Container static final PostgreSQLContainer<?> DB=new PostgreSQLContainer<>("postgres:16-alpine");
    @BeforeAll static void install() throws Exception {DeliveryLab.install(DB);}

    @Test void slotRemovedOrDuplicateOrNoLimitHasNoHold() throws Exception {
        var d=new DeliveryLab(DB,Charge.CPC,false,1);
        var id=UUID.randomUUID();
        d.props.getAdLoad().setEnabled(false);
        assertEquals(Status.ORGANIC,d.issue(id).status());
        d.props.getAdLoad().setEnabled(true);
        assertEquals(Status.ORGANIC,d.issue(id).status());
        assertEquals(1,d.auctions.get());
        var sameFirst=new Context(List.of(42L,91L,92L),d.context.expiresMs());
        var duplicate=d.engine.issue(d.user,UUID.randomUUID(),d.request,sameFirst);
        assertEquals(Status.ORGANIC,duplicate.status());
        assertEquals("0.000000",d.f.balance().held());
        assertEquals(0,d.count("ad_pilot_v1.outbox"));
        assertEquals(0,d.count("ad_pilot_v1.qualification"));
        d.f.jdbc.update("UPDATE finance_v1.account SET delivering=false WHERE scope=?",d.f.scope);
        assertEquals(Status.ORGANIC,d.issue(UUID.randomUUID()).status());
        d.f.jdbc.update("UPDATE finance_v1.account SET delivering=true WHERE scope=?",d.f.scope);
        var issued=d.issue(UUID.randomUUID());
        assertEquals(Status.HELD,issued.status());
        assertEquals("2.000000",d.f.balance().held());
        assertEquals(Status.ORGANIC,d.issue(UUID.randomUUID()).status());
        assertTrue(d.receive(issued,Kind.RELEASE).accepted());
        assertEquals(Status.HELD,d.issue(UUID.randomUUID()).status());
        assertFalse(d.receive(issued,Kind.RELEASE).accepted());
    }

    /** 同物品在自然列表后部也需剔除广告，禁止先占位挤掉自然结果。 */
    @Test void duplicateLaterOnPageCannotDisplaceOrganicOrHoldBudget() throws Exception {
        var d=new DeliveryLab(DB,Charge.CPM,false,2);
        var context=new Context(List.of(91L,92L,42L),d.context.expiresMs());
        var view=d.engine.issue(d.user,UUID.randomUUID(),d.request,context);
        assertEquals(Status.ORGANIC,view.status());
        assertEquals("0.000000",d.f.balance().held());
        assertEquals(0,d.count("ad_pilot_v1.qualification"));
        assertEquals(0,d.count("ad_pilot_v1.outbox"));
    }

    /** 签发后撤权不得转为有效可见，未展示预占由原资格到期释放。 */
    @Test void revokedBeforeVisibilityCannotChargeAndOriginalHoldExpires() throws Exception {
        var d=new DeliveryLab(DB,Charge.CPM,false,2);
        var id=UUID.randomUUID();
        var view=d.issue(id);
        assertEquals(Status.HELD,view.status());
        d.f.time.addAndGet(1000);
        d.f.jdbc.update("UPDATE ad_pilot_v1.member SET active=false WHERE scope=?",d.f.scope);
        assertThrows(PublicErrorException.class,()->d.issue(id));
        assertThrows(PublicErrorException.class,()->d.receive(view,Kind.VISIBLE));
        assertEquals(1,d.count("ad_pilot_v1.outbox"));
        d.f.time.addAndGet(300000);
        assertEquals(1,d.settlement.expire(10));
        assertEquals(0,d.settlement.expire(10));
        assertEquals("0.000000",d.f.balance().held());
        assertEquals("100.000000",d.f.balance().posted());
        assertEquals(2,d.count("ad_pilot_v1.outbox"));
        audit(d,id);
    }

    private static void audit(DeliveryLab d,UUID id) {
        System.out.printf("operation=%s qualification=%s balance=%s%n", id, d.f.jdbc.queryForMap("""
                SELECT ref,ad_id,position_no,charge,day_id,amount,visible_ms,state,settlement
                FROM ad_pilot_v1.qualification WHERE scope=? AND op_id=?
                """,d.f.scope,id.toString()),d.f.balance());
    }

    @Test void cpmVisibilityOwnerAndEvidenceAreCheckedBeforeACharge() throws Exception {
        var d=new DeliveryLab(DB,Charge.CPM,false,2);
        var id=UUID.randomUUID();
        var view=d.issue(id);
        assertEquals(view,d.issue(id));
        assertEquals(1,d.auctions.get());
        assertEquals(2,view.slots().get(1).position());
        assertTrue(view.slots().get(1).sponsored());
        assertEquals("100.000000",d.f.balance().posted());
        assertEquals("2.000000",d.f.balance().held());
        audit(d,id);
        var forged=new PersonalIdentity(d.f.scope,d.user.subject(),d.source,digest("new-device"));
        for(var other:List.of(forged,d.person(digest("stranger")))) {
            assertThrows(PublicErrorException.class,()->d.engine.operation(other,id));
            assertThrows(PublicErrorException.class,()->d.engine.receive(other,UUID.randomUUID(),d.proof(view,Kind.VISIBLE)));
        }
        assertThrows(PublicErrorException.class,()->d.engine.issue(d.user,id,
                new Request("flow-v1","FEED",5,d.request.contextRef()),d.context));
        assertFalse(d.receive(view,Kind.VISIBLE).accepted());
        d.f.time.addAndGet(1000);
        var cmd=UUID.randomUUID();
        var hidden=new ReceiptRequest(view.qualificationRef(),Kind.VISIBLE,2,10000,1000,true);
        assertFalse(d.engine.receive(d.user,cmd,hidden).accepted());
        assertThrows(PublicErrorException.class,()->d.engine.receive(d.user,cmd,d.proof(view,Kind.VISIBLE)));
        assertFalse(d.engine.receive(d.user,UUID.randomUUID(),new ReceiptRequest(view.qualificationRef(),Kind.VISIBLE,
                2,4999,1000,false)).accepted());
        assertThrows(PublicErrorException.class,()->d.engine.receive(d.user,UUID.randomUUID(),
                new ReceiptRequest(view.qualificationRef(),Kind.VISIBLE,3,5000,1000,false)));
        // 比例刚达标，连续时间差 1 毫秒时仍不可扣费。
        assertFalse(d.engine.receive(d.user,UUID.randomUUID(),new ReceiptRequest(view.qualificationRef(),Kind.VISIBLE,
                2,5000,999,false)).accepted());
        assertEquals("2.000000",d.f.balance().held());
        d.f.jdbc.update("UPDATE ad_pilot_v1.placement SET issuing=false WHERE scope=?",d.f.scope);
        assertThrows(PublicErrorException.class,()->d.issue(UUID.randomUUID()));
        var threshold=new ReceiptRequest(view.qualificationRef(),Kind.VISIBLE,2,5000,1000,false);
        var actual=d.engine.receive(d.user,UUID.randomUUID(),threshold);
        assertTrue(actual.accepted());
        assertEquals(Status.CHARGED,actual.status());
        assertEquals(actual,d.engine.receipt(d.user,actual.commandId()));
        assertEquals(actual,d.engine.receive(d.user,actual.commandId(),threshold));
        assertFalse(d.receive(view,Kind.VISIBLE).accepted());
        assertEquals("98.000000",d.f.balance().posted());
        assertEquals(2,d.count("finance_v1.journal"));
        audit(d,id);
        assertEquals(3,d.count("ad_pilot_v1.outbox"));
        d.f.jdbc.update("UPDATE ad_pilot_v1.member SET active=false WHERE scope=?",d.f.scope);
        assertThrows(PublicErrorException.class,()->d.engine.operation(d.user,id));
    }

    @Test void simultaneousClickChargesOnceAndAckLossUsesByteIdenticalFacts() throws Exception {
        var d=new DeliveryLab(DB,Charge.CPC,false,3);
        var view=d.issue(UUID.randomUUID());
        assertFalse(d.receive(view,Kind.CLICK).accepted());
        d.f.time.addAndGet(1200);
        var visible=d.receive(view,Kind.VISIBLE);
        assertTrue(visible.accepted());
        assertEquals(Status.HELD,visible.status());
        assertFalse(d.receive(view,Kind.RELEASE).accepted());
        try(var pool=Executors.newFixedThreadPool(6)) {
            // 所有点击先到屏障，防止后两个任务始终等首批结算后才开始。
            var barrier=new CyclicBarrier(6);
            var clicks=new ArrayList<Future<Receipt>>();
            for(int i=0;i<6;i++) clicks.add(pool.submit(()->{
                barrier.await(5,TimeUnit.SECONDS);
                return d.receive(view,Kind.CLICK);
            }));
            var wins=new AtomicInteger();
            for(var receipt:clicks) if(receipt.get(15,TimeUnit.SECONDS).accepted()) wins.incrementAndGet();
            assertEquals(1,wins.get());
        }
        assertEquals("98.000000",d.f.balance().posted());
        assertEquals(Status.CHARGED,d.engine.receipt(d.user,visible.commandId()).status());
        audit(d,view.operationId());
        var events=new HashMap<String,byte[]>();
        assertEquals(0,d.settlement.deliver(10,(id,body)->{events.put(id,body);throw new IllegalStateException();}));
        assertEquals(3,events.size());
        assertEquals(0,d.settlement.deliver(10,(id,body)->fail()));
        d.f.time.addAndGet(30001);
        assertEquals(3,d.settlement.deliver(10,(id,body)->assertArrayEquals(events.get(id),body)));
        assertEquals(0,d.settlement.deliver(10,(id,body)->fail()));
    }

    @Test void cpaHeldUntilAuthoritativeOutcomeOrOriginalExpiryEvenAfterStop() throws Exception {
        var d=new DeliveryLab(DB,Charge.CPA,false,2);
        var first=d.issue(UUID.randomUUID());
        var next=d.issue(UUID.randomUUID());
        d.f.time.addAndGet(1100);
        assertTrue(d.receive(first,Kind.VISIBLE).accepted());
        assertFalse(d.receive(first,Kind.CLICK).accepted());
        d.f.jdbc.update("UPDATE ad_pilot_v1.placement SET issuing=false,receiving=false WHERE scope=?",d.f.scope);
        assertThrows(PublicErrorException.class,()->d.receive(next,Kind.VISIBLE));
        d.f.time.set(first.expiresMs());
        assertEquals(2,d.settlement.expire(10));
        assertEquals(0,d.settlement.expire(10));
        assertEquals("0.000000",d.f.balance().held());
        assertEquals("100.000000",d.f.balance().posted());
        var ended=d.engine.operation(d.user,first.operationId());
        assertEquals(Status.RELEASED,ended.status());
        assertTrue(ended.slots().isEmpty());
        audit(d,first.operationId());
        audit(d,next.operationId());
    }

    @Test void failedOutboxRollsBackReservationAndRecoversOriginalPreparation() throws Exception {
        var d=new DeliveryLab(DB,Charge.CPM,false,2);
        UUID id=UUID.randomUUID();
        d.f.jdbc.execute("ALTER TABLE ad_pilot_v1.outbox ADD CONSTRAINT reject_fact CHECK(scope<>'"+d.f.scope+"') NOT VALID");
        try {
            assertThrows(DataAccessException.class,()->d.issue(id));
            assertEquals("0.000000",d.f.balance().held());
            assertEquals(Status.PREPARED,d.engine.operation(d.user,id).status());
            assertEquals(0,d.count("ad_pilot_v1.budget"));
        } finally {d.f.jdbc.execute("ALTER TABLE ad_pilot_v1.outbox DROP CONSTRAINT reject_fact");}
        var view=d.issue(id);
        assertEquals(Status.HELD,view.status());
        assertEquals(1,d.auctions.get());
        d.f.time.set(view.expiresMs());
        var late=d.receive(view,Kind.VISIBLE);
        assertFalse(late.accepted());
        assertEquals(Status.RELEASED,late.status());
        assertEquals(1,d.count("finance_v1.journal"));
    }

    @Test void randomizedControlIsNeverReplacedChargedOrLoggedAndMissingScoreStopsNewTrials() throws Exception {
        var d=new DeliveryLab(DB,Charge.CPM,true,5);
        var control=d.arm(false);
        var treated=d.arm(true);
        for(int i=0;i<3;i++) {
            var plain=d.engine.issue(control,UUID.randomUUID(),d.request,d.context);
            assertEquals(Status.ORGANIC,plain.status());
            assertTrue(plain.slots().stream().noneMatch(Slot::sponsored));
            assertNull(plain.qualificationRef());
        }
        assertEquals(0,d.count("ad_trial_v1.activity"));
        assertEquals(0,d.count("ad_pilot_v1.qualification"));
        assertEquals(0,d.count("ad_pilot_v1.outbox"));
        assertEquals(0,d.count("ad_pilot_v1.budget"));
        var issued=d.engine.issue(treated,UUID.randomUUID(),d.request,d.context);
        assertEquals(Status.HELD,issued.status());
        d.f.time.addAndGet(1000);
        assertTrue(d.engine.receive(treated,UUID.randomUUID(),d.proof(issued,Kind.VISIBLE)).accepted());
        assertEquals(3,d.count("ad_trial_v1.activity"));
        assertEquals(2,d.count("ad_trial_v1.participant"));
        assertEquals(4,d.count("ad_trial_v1.opportunity"));
        d.missingScore=true;
        assertEquals(Status.ORGANIC,d.issue(UUID.randomUUID()).status());
        assertThrows(PublicErrorException.class,()->d.issue(UUID.randomUUID()));
        assertEquals("98.000000",d.f.balance().posted());
    }
}
