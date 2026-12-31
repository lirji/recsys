package com.recsys.behavior.events;

import com.recsys.behavior.personal.*;
import com.recsys.behavior.personal.VerifiedReceiptService.*;
import com.recsys.common.personal.PersonalIdentity;
import com.recsys.common.personal.PersonalProof;
import com.recsys.common.exposure.NaturalQualification.Policy;
import com.recsys.platform.web.PublicHttpException;
import org.junit.jupiter.api.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataIntegrityViolationException;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import static java.util.UUID.randomUUID;
import static org.junit.jupiter.api.Assertions.*;

/** 隔离数据库验证可见回执和可靠点击同事务、乱序、撤权及并发重试。 */
@Testcontainers
class VerifiedReceiptPostgresTest {
    @Container static final PostgreSQLContainer<?> PG=new PostgreSQLContainer<>("postgres:16-alpine");
    BehaviorEventsFixture f;
    VerifiedReceiptService service;
    PersonalIdentity p=PersonalIdentity.fromClaims("test","issuer","org","sub","app","sid");
    UUID ref=randomUUID(),exposure=randomUUID(),op=randomUUID(),delivery=randomUUID();
    Policy policy=new Policy("natural-text-v1",5000,1000,300000);
    long issued;
    boolean measure=true;
    String traffic="ISOLATED";
    PersonalProof proof() {
        return new PersonalProof(p,op,delivery,exposure,ref,7,42,2,"Sports","FEED","test:hot","exp-v1",
                "HOT","HOT","OK","v1",traffic,policy,issued,issued+policy.ttlMs(),measure,null,false);
    }
    @BeforeEach void setup() throws Exception { setup(PG); }
    void setup(PostgreSQLContainer<?> pg) throws Exception {
        f=new BehaviorEventsFixture(pg,true);
        f.jdbc.execute("DROP SCHEMA IF EXISTS personal_receipt_v1 CASCADE");
        f.jdbc.execute(new ClassPathResource("db/personal-receipt/V001__personal_receipt.sql")
                .getContentAsString(StandardCharsets.UTF_8));
        issued=f.jdbc.queryForObject("SELECT floor(extract(epoch FROM clock_timestamp())*1000)::bigint-6000",Long.class);
        service=create(true);
    }
    VerifiedReceiptService create(boolean enabled) {
        return new VerifiedReceiptService(req->proof(),f.repo,f.sessions,true,enabled,false);
    }
    Command visible() { return visible(new Evidence(5000,1000,true,true)); }
    Command visible(Evidence e) { return new Command(randomUUID(),Kind.VISIBLE,ref,exposure,policy.version(),e); }
    Command click() { return new Command(randomUUID(),Kind.CLICK,ref,exposure,policy.version(),null); }
    int count(String table) {
        return f.jdbc.queryForObject("SELECT count(*) FROM personal_receipt_v1."+table,Integer.class);
    }
    void fails(int code, org.junit.jupiter.api.function.Executable action) {
        assertEquals(code,assertThrows(PublicHttpException.class,action).getStatusCode().value());
    }
    @Test void earlyClickConvergesWithParallelVisibleAndDuplicateClick() throws Exception {
        var early=click();
        var pending=service.submit(p,early);
        assertEquals(State.PENDING,pending.state());
        assertEquals(0,f.count("user_behavior"));
        var seen=visible();
        try(var pool=Executors.newFixedThreadPool(6)) {
            var start=new CountDownLatch(1);
            List<Future<Reply>> futures=new ArrayList<>();
            for(var command:List.of(seen,seen,visible(),click(),early,click())) {
                futures.add(pool.submit(()->{start.await();return service.submit(p,command);}));
            }
            start.countDown();
            for(var job:futures) job.get(20,TimeUnit.SECONDS);
            assertEquals(futures.get(0).get(),futures.get(1).get());
        }
        var accepted=service.find(p,early.id());
        assertEquals(State.COMPLETED,accepted.state());
        assertEquals(pending.receiptId(),accepted.receiptId());
        assertEquals(accepted,create(false).submit(p,early));
        fails(403,()->create(false).submit(p,click()));
        assertEquals(1,f.count("user_behavior"));
        assertEquals(1,f.count("behavior_event_outbox"));
        assertEquals("READY",f.state(f.lastId()));
        assertEquals("me-v1/ISOLATED/test/"+exposure,f.jdbc.queryForObject("SELECT exposure_id FROM user_behavior",String.class));
        assertEquals(2,count("fact"));assertEquals(1,count("outbox"));
        assertEquals(5,count("command"));
        // 旧行为表为无时区时间戳，按写入所用 JDBC 时区还原后再比对毫秒。
        var ts=f.jdbc.queryForObject("SELECT ts FROM user_behavior",java.sql.Timestamp.class);
        assertEquals(ts.getTime(),f.jdbc.queryForObject("SELECT observed_ms FROM personal_receipt_v1.fact WHERE kind='CLICK'",Long.class));
        assertTrue(f.jdbc.queryForObject("""
            SELECT a.event_id=e.event_id
            FROM personal_receipt_v1.fact a JOIN user_behavior b ON b.id=a.behavior_id
            CROSS JOIN behavior_event_outbox e WHERE a.kind='CLICK'""",Boolean.class));
    }
    @Test void deliveryLeasePreventsStaleAckAndLimitsPoisonRetries() {
        service.submit(p,visible());
        var sql=f.sessions.getMapper(com.recsys.behavior.persistence.mapper.primary.PersonalOutboxMapper.class);
        var lane=new com.recsys.behavior.persistence.mapper.primary.PersonalOutboxMapper.Lane("test","ISOLATED");
        assertNull(sql.claim(new com.recsys.behavior.persistence.mapper.primary.PersonalOutboxMapper.Lane("test","VERIFIED_VISIBLE")));
        var first=sql.claim(lane);
        assertNotNull(first);assertNull(sql.claim(lane));
        assertThrows(Exception.class,()->f.jdbc.update("UPDATE personal_receipt_v1.outbox SET payload='{}'"));
        assertThrows(Exception.class,()->f.jdbc.update("UPDATE personal_receipt_v1.exposure SET item_id=201"));
        assertThrows(Exception.class,()->f.jdbc.update("UPDATE personal_receipt_v1.fact SET observed_ms=42"));
        f.jdbc.update("UPDATE personal_receipt_v1.outbox SET due_at=now()-interval '1 second'");
        var second=sql.claim(lane);
        assertTrue(second.fence()>first.fence());
        assertEquals(first.eventId(),second.eventId());
        assertEquals(0,sql.finish(first,"PUBLISHED"));
        assertEquals(1,sql.finish(second,"READY"));
        f.jdbc.update("UPDATE personal_receipt_v1.outbox SET attempts=7,due_at=now()-interval '1 second'");
        var producer=new org.apache.kafka.clients.producer.MockProducer<String,String>(true,
                new org.apache.kafka.common.serialization.StringSerializer(),
                new org.apache.kafka.common.serialization.StringSerializer());
        producer.sendException=new IllegalStateException("broker unavailable");
        var relay=new PersonalEventRelay(sql,lane,producer);
        assertEquals(PersonalEventRelay.Result.PAUSED,relay.relayOne());
        assertEquals(PersonalEventRelay.Result.EMPTY,relay.relayOne());
        assertEquals("PAUSED",f.jdbc.queryForObject("SELECT state FROM personal_receipt_v1.outbox",String.class));
    }

    @Test void failureOnFinalAcceptanceLeavesNoPartialCommitAndOriginalIdRetries() {
        var early=click();var seen=visible();
        service.submit(p,early);
        f.jdbc.execute("ALTER TABLE personal_receipt_v1.fact ADD CONSTRAINT inject_failure CHECK(behavior_id IS NULL)");
        assertThrows(DataIntegrityViolationException.class,()->service.submit(p,seen));
        assertEquals(0,f.count("user_behavior"));assertEquals(0,f.count("behavior_event_outbox"));
        assertEquals(1,count("command"));assertEquals(0,count("outbox"));
        assertEquals(State.PENDING,service.find(p,early.id()).state());
        f.jdbc.execute("ALTER TABLE personal_receipt_v1.fact DROP CONSTRAINT inject_failure");
        assertTrue(service.submit(p,seen).qualified());assertTrue(service.find(p,early.id()).qualified());
        assertEquals(1,f.count("behavior_event_outbox"));
    }
    @Test void changedEvidencePolicyWrongPersonAndRevocationFailClosed() {
        Command seen=visible();
        fails(409,()->service.submit(p,new Command(seen.id(),Kind.VISIBLE,ref,exposure,"new-version",seen.evidence())));
        fails(503,()->service.submit(p,new Command(seen.id(),Kind.VISIBLE,randomUUID(),exposure,policy.version(),seen.evidence())));
        assertEquals(0,count("exposure"));
        traffic="VERIFIED_VISIBLE";
        fails(403,()->service.submit(p,seen));
        traffic="ISOLATED";
        assertTrue(service.submit(p,seen).qualified());
        fails(409,()->service.submit(p,new Command(seen.id(),Kind.VISIBLE,ref,exposure,policy.version(),new Evidence(5001,1000,true,true))));
        var other=PersonalIdentity.fromClaims("test","issuer","org","another","app","sid");
        fails(404,()->service.find(other,seen.id()));
        measure=false;
        fails(403,()->service.find(p,seen.id()));
        fails(403,()->service.submit(p,click()));
        measure=true;delivery=randomUUID();
        fails(409,()->service.find(p,seen.id()));
        fails(409,()->service.submit(p,click()));
        assertEquals(1,count("command"));assertEquals(0,f.count("user_behavior"));
    }
    @Test void rejectedEvidenceNeverBecomesQualifiedAndLateClickCannotAttach() {
        var hidden=visible(new Evidence(9000,1000,true,false));
        assertEquals("NOT_FOREGROUND",service.submit(p,hidden).reasonCode());
        assertEquals("BELOW_THRESHOLD",service.submit(p,visible(new Evidence(4999,1000,true,true))).reasonCode());
        assertEquals("BELOW_THRESHOLD",service.submit(p,visible(new Evidence(5000,999,true,true))).reasonCode());
        assertEquals("INTERVAL_INVALID",service.submit(p,visible(new Evidence(5000,299999,true,true))).reasonCode());
        assertEquals(0,count("fact"));assertEquals(0,count("outbox"));
        service.submit(p,visible());
        assertFalse(service.find(p,hidden.id()).qualified());
        delivery=randomUUID();op=randomUUID();exposure=randomUUID();ref=randomUUID();issued-=300000;
        assertEquals("EXPIRED",service.submit(p,click()).reasonCode());
        assertEquals("EXPIRED",service.submit(p,visible()).reasonCode());
        assertEquals(0,f.count("user_behavior"));
    }

    /** 15 点击先到后撤权，旧标签页与重建服务都不能在撤权期补齐可见并形成行为。 */
    @Test void pendingClickCannotBeCompletedDuringRevocation() {
        var early=click();
        var seen=visible();
        var pending=service.submit(p,early);
        assertEquals(State.PENDING,pending.state());
        measure=false;
        var restarted=create(true);
        for(var tab:List.of(service,restarted)) {
            fails(403,()->tab.find(p,early.id()));
            fails(403,()->tab.submit(p,early));
            fails(403,()->tab.submit(p,seen));
        }
        assertEquals(1,count("command"));
        assertEquals(0,f.count("user_behavior"));
        assertEquals(0,f.count("behavior_event_outbox"));
        measure=true;
        assertEquals(pending.receiptId(),restarted.find(p,early.id()).receiptId());
        assertTrue(restarted.submit(p,seen).qualified());
        var completed=service.submit(p,early);
        assertEquals(State.COMPLETED,completed.state());
        assertEquals(pending.receiptId(),completed.receiptId());
        assertEquals(1,f.count("user_behavior"));
        assertEquals(1,f.count("behavior_event_outbox"));
    }
}
