package com.recsys.behavior.events;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.behavior.personal.SessionEventService;
import com.recsys.behavior.personal.SessionEventService.Event;
import com.recsys.common.personal.PersonalIdentity;
import com.recsys.common.personal.PersonalSession.*;
import com.recsys.platform.web.PublicHttpException;
import org.junit.jupiter.api.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.*;
import static com.recsys.platform.web.PersonalRequests.denied;
import static java.util.UUID.randomUUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 真实 PG 验证会话与原可见/点击事实关联、回放、乱序、清理和跨设备隔离。 */
@Testcontainers
class PersonalSessionPostgresTest {
    @Container static final PostgreSQLContainer<?> PG=new PostgreSQLContainer<>("postgres:16-alpine");
    VerifiedReceiptPostgresTest v=new VerifiedReceiptPostgresTest();
    PersonalIdentity p=v.p;
    StringRedisTemplate redis=mock(StringRedisTemplate.class);
    SessionEventService service;
    boolean permitted=true;
    UUID ref;
    UUID open=randomUUID();
    long now;
    SessionEventService service(boolean enabled) {
        return new SessionEventService(t->{
            if(!permitted) throw denied();
            if(t.itemId()==null) return new Permit(t,7,"ISOLATED",null,null,null,null);
            if(t.itemId()!=42 || !v.delivery.equals(t.deliveryId()) || !ref.equals(t.sessionRef())) throw denied();
            return new Permit(t,7,"ISOLATED",v.exposure,PersonalIdentity.reference("genre"),v.issued,v.issued+300000);
        },v.f.sessions,redis,"test",enabled,false);
    }
    @BeforeEach void setup() throws Exception {
        v.setup(PG);
        v.f.jdbc.execute(new ClassPathResource("db/personal-receipt/V002__personal_sessions.sql").getContentAsString(StandardCharsets.UTF_8));
        service=service(true);
        ref=UUID.fromString(service.control(p,open,Action.OPEN,null).sessionRef());
        // 用数据库时间构造可验证的过去区间，不依赖测试机与数据库容器的时钟误差。
        v.f.jdbc.execute("UPDATE personal_receipt_v1.session_owner SET opened_ms=opened_ms-10000,hard_ms=hard_ms-10000");
        now=v.f.jdbc.queryForObject("SELECT floor(extract(epoch FROM clock_timestamp())*1000)::bigint-50",Long.class);
    }
    Event event(int seq,Kind kind,int duration,long at) { return new Event(ref,seq,v.delivery,42,kind,at,duration,true,true); }
    int sessions() { return v.f.jdbc.queryForObject("SELECT count(*) FROM personal_receipt_v1.outbox WHERE kind='SESSION'",Integer.class); }
    @Test void singleDeviceOwnershipAndOutOfOrderEventsCloseWithoutReviving() throws Exception {
        var event=event(3,Kind.CLICK,0,now);
        var id=randomUUID();
        v.fails(409,()->service.submit(p,id,event));
        v.service.submit(p,v.visible());v.service.submit(p,v.click());
        assertEquals("2",service.submit(p,id,event).generation());
        assertEquals("2",service.submit(p,id,event).generation());
        assertEquals("2",service.submit(p,randomUUID(),event).generation());
        v.fails(409,()->service.submit(p,randomUUID(),event(3,Kind.CLICK,0,now-1)));
        v.fails(409,()->service.submit(p,randomUUID(),event(4,Kind.CLICK,0,now)));
        assertEquals("3",service.submit(p,randomUUID(),event(1,Kind.DWELL,1000,now-1500)).generation());
        v.fails(409,()->service.submit(p,randomUUID(),event(2,Kind.DWELL,1200,now-1000)));
        assertEquals("4",service.submit(p,randomUUID(),event(2,Kind.PLAY,1200,now)).generation());
        v.fails(409,()->service.submit(p,randomUUID(),event(5,Kind.PLAY,1000,now)));
        assertEquals(3,v.count("session_signal"));
        String stored=v.f.jdbc.queryForObject("SELECT payload::jsonb->'payload' FROM personal_receipt_v1.outbox WHERE kind='SESSION' AND (payload::jsonb->>'version')='4'",String.class);
        var snapshot=new ObjectMapper().readValue(stored,Snapshot.class);
        var point=snapshot.recent().getFirst();
        assertEquals(1000,point.dwellMs());assertEquals(1200,point.playMs());assertEquals(now,point.occurredMs());
        assertTrue(point.clicked());assertEquals(3,sessions());
        Owner owner=new Owner(p,ref);
        assertFalse(service.context(owner).synchronizedView());
        @SuppressWarnings("unchecked") HashOperations<String,Object,Object> hashes=mock(HashOperations.class);
        when(redis.opsForHash()).thenReturn(hashes);
        when(hashes.get(anyString(),eq("snapshot"))).thenReturn(stored);
        assertEquals(snapshot,service.context(owner).snapshot());
        var b=PersonalIdentity.fromClaims("test","issuer","org","sub","app","other");
        v.fails(404,()->service.context(new Owner(b,ref)));
        v.fails(404,()->service.find(b,id,true));
        v.fails(404,()->service.control(b,randomUUID(),Action.CLOSE,ref));
        var close=randomUUID();
        assertEquals("CLOSED",service(false).control(p,close,Action.CLOSE,ref).state());
        assertEquals("CLOSED",service.find(p,open,false).state());
        assertEquals("CLOSED",service.find(p,id,true).state());
        v.fails(409,()->service.context(owner));
        v.fails(409,()->service.submit(p,randomUUID(),event(6,Kind.PLAY,1400,now)));
        assertEquals(0,v.count("session_signal"));assertEquals(4,sessions());
        assertEquals("CLOSED",service.control(p,close,Action.CLOSE,ref).state());
    }

    @Test void hiddenStopRevocationExpiryAndConcurrentNewOpen() throws Exception {
        v.service.submit(p,v.visible());
        var hidden=new Event(ref,1,v.delivery,42,Kind.DWELL,now,1000,true,false);
        v.fails(403,()->service.submit(p,randomUUID(),hidden));
        v.fails(403,()->service(false).submit(p,randomUUID(),event(1,Kind.DWELL,1000,now)));
        v.fails(409,()->service.submit(p,randomUUID(),event(1,Kind.DWELL,1000,now+60000)));
        service.submit(p,randomUUID(),event(1,Kind.DWELL,1000,now));
        permitted=false;
        v.fails(403,()->service.find(p,open,false));
        assertEquals(0,v.count("session_signal"));
        assertEquals(2,sessions());
        permitted=true;
        var second=randomUUID();
        try(var pool=Executors.newFixedThreadPool(2)) {
            var a=pool.submit(()->service.control(p,second,Action.OPEN,null));
            var b=pool.submit(()->service.control(p,second,Action.OPEN,null));
            assertEquals(a.get(5,TimeUnit.SECONDS),b.get(5,TimeUnit.SECONDS));
        }
        assertEquals(2,v.count("session_owner"));
        v.f.jdbc.execute("UPDATE personal_receipt_v1.session_owner SET idle_ms=opened_ms WHERE NOT closed");
        assertEquals("EXPIRED",service.find(p,second,false).state());
        assertEquals(1,service(false).expire());assertEquals(0,service.expire());
        assertEquals("CLOSED",service.find(p,second,false).state());
        assertEquals(3,sessions());
    }

    @Test void projectionInsertFailureRollsBackInterestAndSequence() {
        v.service.submit(p,v.visible());
        v.f.jdbc.execute("ALTER TABLE personal_receipt_v1.outbox ADD CONSTRAINT inject_fault CHECK(kind='VISIBLE')");
        var cmd=randomUUID();
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->service.submit(p,cmd,event(1,Kind.DWELL,1200,now)));
        assertEquals(0,v.count("session_signal"));assertEquals(0,sessions());
        v.fails(404,()->service.find(p,cmd,true));
        v.f.jdbc.execute("ALTER TABLE personal_receipt_v1.outbox DROP CONSTRAINT inject_fault");
        assertEquals("2",service.submit(p,cmd,event(1,Kind.DWELL,1200,now)).generation());
    }
}
