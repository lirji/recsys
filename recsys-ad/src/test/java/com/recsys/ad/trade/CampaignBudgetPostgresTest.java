package com.recsys.ad.trade;

import com.recsys.common.ad.pilot.CampaignBook.*;
import com.recsys.common.error.PublicErrorException;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;

import java.util.UUID;
import java.util.concurrent.*;

import static com.recsys.ad.trade.FinanceLedger.day;
import static org.junit.jupiter.api.Assertions.*;

/** 真实行锁验证发布、目录、资金和分层额度。 */
@Testcontainers
class CampaignBudgetPostgresTest {
    @Container static final PostgreSQLContainer<?> DB=new PostgreSQLContainer<>("postgres:16-alpine");
    PilotFixture f;
    CampaignPilotFixture c;
    @BeforeAll static void install() throws Exception {
        PilotFixture.install(DB,"ad-pilot/V001__campaign.sql");
        CampaignPilotFixture.catalog(new JdbcTemplate(new DriverManagerDataSource(DB.getJdbcUrl(),DB.getUsername(),DB.getPassword())));
    }
    @BeforeEach void start() throws Exception {
        f=new PilotFixture(DB);
        c=new CampaignPilotFixture(f);
        c.ad(3,true);
    }

    private boolean hold(long amount,String id) {
        return f.store.tx.execute(tx->{
            var a=f.ledger.lock(f.advertiser);
            long now=f.time.get();
            var t=c.books.eligible(f.advertiser,18,42,Charge.CPC,null,now);
            if(t==null || !c.books.reserve(a,t,day(now),amount)) return false;
            f.ledger.reserve(a,id,amount,now);
            return true;
        });
    }

    @Test void priorGenerationDigestAndCatalogMustAllMatch() throws Exception {
        f.topUp("100");
        var before=c.message(1,Charge.CPC,State.ACTIVE,"30","20","10");
        var after=c.message(2,Charge.CPC,State.PAUSED,"30","20","10");
        assertFalse(hold(1,"missing"));
        assertThrows(PublicErrorException.class,()->c.books.publish(after));
        var ack=c.books.publish(before);
        assertEquals(ack,c.books.publish(before));
        assertThrows(PublicErrorException.class,()->c.books.publish(c.message(1,Charge.CPC,State.ACTIVE,"30","20","9")));
        assertThrows(PublicErrorException.class,()->c.books.publish(new PublisherMessage(f.scope,c.source,f.advertiser,
                1,before.commandId(),"f".repeat(64),before.snapshot())));
        c.ad(4,true);
        assertFalse(hold(1,"wrong"));
        c.ad(3,false);
        assertFalse(hold(1,"inactive"));
        c.ad(3,true);
        f.jdbc.update("UPDATE catalog_projection_control SET state='PAUSED'");
        assertFalse(hold(1,"consumer"));
        f.jdbc.update("UPDATE catalog_projection_control SET state='RUNNING'");
        assertTrue(hold(1,"accepted"));
        c.books.publish(after);
        assertEquals(ack,c.books.publish(before));
        assertFalse(hold(1,"paused"));
        assertEquals("0.000001",f.balance().held());
    }

    @Test void hierarchyLastShareAndOriginalBudgetDayHaveSingleWinner() throws Exception {
        f.topUp("120");
        long owner=f.advertiser;
        for(int generation=1;generation<=3;generation++) {
            c.books.publish(c.message(generation,Charge.CPC,State.ACTIVE,generation==1?"9":"30",
                    generation==2?"9":"40",generation==3?"9":"50"));
            assertFalse(hold(10000000,"oversize"));
            assertEquals(0,f.jdbc.queryForObject("SELECT count(*) FROM ad_pilot_v1.budget WHERE scope=?",Integer.class,f.scope));
        }
        var start=new CountDownLatch(1);
        String winner;
        try(var pool=Executors.newFixedThreadPool(2)) {
            Callable<String> attempt=()->{
                String id=UUID.randomUUID().toString();
                start.await();
                return hold(9000000,id)?id:null;
            };
            var first=pool.submit(attempt);
            var other=pool.submit(attempt);
            start.countDown();
            var a=first.get(10,TimeUnit.SECONDS);
            var b=other.get(10,TimeUnit.SECONDS);
            assertNotEquals(a==null,b==null);
            winner=a!=null?a:b;
        }
        int d=day(f.time.get());
        f.time.set(FinanceLedger.end(d));
        c.books.publish(c.message(4,Charge.CPC,State.PAUSED,"30","20","5"));
        f.store.tx.executeWithoutResult(tx->{
            var a=f.ledger.lock(owner);
            c.books.settle(a,11,21,d,9000000,true);
            f.ledger.settle(a,winner,9000000,true,PilotStore.digest("evidence"),f.time.get());
        });
        assertEquals(3,f.jdbc.queryForObject("SELECT count(*) FROM ad_pilot_v1.budget WHERE scope=? AND day_id=? AND held=0 AND charged=9000000",Integer.class,f.scope,d));
        assertEquals("111.000000",f.balance().available());
        assertEquals("0.000000",f.balance().held());
    }
}
