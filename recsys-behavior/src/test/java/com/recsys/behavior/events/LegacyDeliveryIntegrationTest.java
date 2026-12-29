package com.recsys.behavior.events;

import com.recsys.behavior.legacy.*;
import com.recsys.common.behavior.LegacyDelivery;
import com.recsys.common.constant.ActionType;
import com.recsys.common.dto.RecommendItem;
import com.recsys.common.rank.RankedItem;
import com.recsys.persistence.spring.SpringSqlSessions;
import com.recsys.platform.security.*;
import com.recsys.platform.web.*;
import com.recsys.rank.RankRouter;
import com.recsys.recengine.experiment.ExposureLogger;
import com.recsys.recengine.legacy.*;
import com.recsys.recengine.persistence.mapper.primary.*;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;

import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static com.recsys.recengine.legacy.LegacyDeliveryRelay.State.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** 引擎和行为各持独占 PostgreSQL，签名回环 HTTP 使用真实鉴权过滤器、控制器与事务。 */
@Testcontainers
class LegacyDeliveryIntegrationTest {
    @Container static final PostgreSQLContainer<?> ENGINE=new PostgreSQLContainer<>("postgres:16-alpine");
    @Container static final PostgreSQLContainer<?> EVENTS=new PostgreSQLContainer<>("postgres:16-alpine");
    final AuthProperties auth=new AuthProperties();
    final String scope="compatibility";
    final List<HttpServer> hosts=new ArrayList<>();
    final AtomicInteger lookups=new AtomicInteger();
    JdbcTemplate engine;
    BehaviorEventsFixture f;
    LegacyDeliveryStore store;
    LegacyDeliveryInbox inbox;
    LegacyDeliveryMapper sql;
    Function<DeliveryEnvelope,LegacyDelivery.Ack> send;
    final RankRouter.Decision decision=new RankRouter.Decision(
            List.of(new RankedItem(42,.8,Map.of())),"onnx","rule","not_ready","build1");

    URI expose(Object controller) throws Exception {
        var mvc=MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new GlobalExceptionHandler())
                .addFilters(new InternalTokenAuthFilter(auth)).build();
        var host=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        hosts.add(host);
        host.createContext(LegacyDelivery.PATH,exchange->{
            SecurityContextHolder.clearContext();
            try(exchange) {
                if(exchange.getRequestURI().getPath().endsWith("lookup")) lookups.incrementAndGet();
                var request=post(exchange.getRequestURI()).contentType("application/json")
                        .content(exchange.getRequestBody().readAllBytes());
                var token=exchange.getRequestHeaders().getFirst(auth.getInternalHeader());
                if(token!=null) request.header(auth.getInternalHeader(),token);
                var result=mvc.perform(request).andReturn().getResponse();
                byte[] bytes=result.getContentAsByteArray();
                exchange.getResponseHeaders().set("Content-Type","application/json");
                exchange.sendResponseHeaders(result.getStatus(),bytes.length);
                exchange.getResponseBody().write(bytes);
            } catch(Exception failure) { throw new IllegalStateException(failure); }
            finally { SecurityContextHolder.clearContext(); }
        });
        host.start();
        return URI.create("http://127.0.0.1:"+host.getAddress().getPort());
    }
    static String ddl(String resource) throws Exception {
        return new ClassPathResource("db/"+resource).getContentAsString(StandardCharsets.UTF_8);
    }
    @BeforeEach void setup() throws Exception {
        auth.setInternalSecret(UUID.randomUUID().toString());
        var ds=new DriverManagerDataSource(ENGINE.getJdbcUrl(),ENGINE.getUsername(),ENGINE.getPassword());
        engine=new JdbcTemplate(ds);
        engine.execute("DROP SCHEMA IF EXISTS legacy_delivery_v1 CASCADE");
        engine.execute(ddl("legacy-delivery/V001__delivery_outbox.sql"));
        f=new BehaviorEventsFixture(EVENTS,true);
        f.jdbc.execute("DROP SCHEMA IF EXISTS legacy_inbox_v1 CASCADE");
        f.jdbc.execute(ddl("legacy-delivery/V001__delivery_inbox.sql"));
        f.jdbc.execute(ddl("rank-evidence/V001__rank_evidence.sql"));
        String source=f.jdbc.queryForObject("SELECT source_id::text FROM behavior_event_source",String.class);
        for(var pair:Map.of("legacy_delivery_v1",engine,"legacy_inbox_v1",f.jdbc).entrySet()) {
            pair.getValue().update("INSERT INTO "+pair.getKey()+".binding(scope,source_id,approval,active) VALUES(?,?::uuid,'test',true)",scope,source);
        }
        var sessions=new SqlSessionTemplate(SpringSqlSessions.create(ds,"classpath*:mapper/recengine/primary/LegacyDeliveryMapper.xml"));
        sql=sessions.getMapper(LegacyDeliveryMapper.class);
        store=new LegacyDeliveryStore(sessions,auth,scope,true,false);
        var lookup=expose(new LegacyDeliveryProofController(store,auth));
        inbox=new LegacyDeliveryInbox(f.sessions,auth,scope,lookup,true,false);
        var destination=expose(new LegacyDeliveryReceiver(inbox,auth));
        var http=new InternalServiceHttp(auth,destination,InternalServiceHttp.Channel.LEGACY_ACCEPT);
        send=message->http.post(LegacyDelivery.ACCEPT,message,LegacyDelivery.Ack.class);
        var wrong=new AuthProperties();wrong.setInternalSecret(UUID.randomUUID().toString());
        var unauthorized=new InternalServiceHttp(wrong,lookup,InternalServiceHttp.Channel.LEGACY_LOOKUP);
        var query=new LegacyDelivery.Query(scope,source,LegacyDelivery.exposure(scope),7,42);
        assertEquals(403,assertThrows(PublicHttpException.class,()->unauthorized.post("lookup",query,LegacyDelivery.Proof.class))
                .getStatusCode().value());
        lookups.set(0);
    }
    @AfterEach void cleanup() { hosts.forEach(host->host.stop(0)); }
    List<RecommendItem> page() {
        return List.of(new RecommendItem(42,.8,List.of("HOT"),"private",LegacyDelivery.exposure(scope)),
                new RecommendItem(49,.6,List.of("U2U"),"private",LegacyDelivery.exposure(scope)));
    }
    LegacyDelivery reserve() { return store.commit(7,"feed","rank:actual",page(),"v2",decision); }
    void due() { engine.update("UPDATE legacy_delivery_v1.outbox SET due_at=now()-interval '1 second' WHERE state<>'PUBLISHED'"); }

    @Test void fastClickBeforeProjectionAndDuplicateAfterLostAcknowledgement() {
        var legacy=mock(EngineBehaviorMapper.class);
        var logger=new ExposureLogger(legacy,mock(StringRedisTemplate.class),f.metrics);
        logger.useReliableStore(store);
        var page=page();
        logger.logWithEvidence(7,"feed","rank:actual",page,"v2",decision);
        verifyNoInteractions(legacy);
        String id=page.getFirst().exposureId();
        var service=f.service();service.configureDelivery(inbox);
        assertEquals(0,f.count("user_behavior"));
        assertThrows(PublicHttpException.class,()->inbox.proof(id,8,42));
        assertThrows(PublicHttpException.class,()->inbox.proof(id,7,43));
        assertThrows(PublicHttpException.class,()->inbox.proof(LegacyDelivery.exposure("wrong"),7,42));
        assertThrows(PublicHttpException.class,()->service.record(f.event(ActionType.IMPRESSION,id)));
        service.record(f.event(ActionType.CLICK,id));
        assertEquals("rank:actual",f.jdbc.queryForObject("SELECT bucket FROM user_behavior",String.class));
        assertEquals("feed",f.jdbc.queryForObject("SELECT scene FROM user_behavior",String.class));
        assertEquals(1,f.count("behavior_event_outbox"));
        int before=lookups.get();
        var lost=new LegacyDeliveryRelay(store,msg->{send.apply(msg);throw new IllegalStateException("lost");});
        assertEquals(RETRY,lost.relayOne());
        assertEquals(3,f.count("user_behavior"));
        due();
        var restored=new LegacyDeliveryRelay(store,send);
        assertEquals(PUBLISHED,restored.relayOne());
        assertEquals(EMPTY,restored.relayOne());
        hosts.getFirst().stop(0);
        f.jdbc.update("UPDATE legacy_inbox_v1.binding SET active=false");
        var reader=new LegacyDeliveryInbox(f.sessions,auth,scope,URI.create("http://127.0.0.1:1"),true,false);
        service.configureDelivery(reader);
        service.record(f.event(ActionType.CLICK,id));
        assertEquals(before,lookups.get());
        assertEquals(3,f.count("user_behavior"));assertEquals(1,f.count("behavior_event_outbox"));
        assertEquals("rule",f.jdbc.queryForObject("SELECT served FROM rank_delivery_evidence",String.class));
        assertEquals("v2",f.jdbc.queryForObject("SELECT experiment_version FROM rank_delivery_evidence",String.class));
        f.jdbc.update("UPDATE legacy_inbox_v1.binding SET active=true");
        assertThrows(Exception.class,()->f.impression("old-path"));
        assertThrows(Exception.class,()->engine.update("DELETE FROM legacy_delivery_v1.outbox"));
    }

    private LegacyDeliveryMapper.Claim takeOver() throws InterruptedException {
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(25);
        while(System.nanoTime()<end) {
            var claim=sql.claim(scope);
            if(claim!=null) return claim;
            Thread.sleep(200);
        }
        throw new AssertionError("发送租约未按数据库时间释放");
    }

    @Test void snapshotsAreAtomicAndOldFenceCannotConfirm() throws Exception {
        var batch=reserve();
        var first=sql.claim(scope);
        assertNotNull(first);assertNull(sql.claim(scope));
        // 发送中不可直接篡改租约；等真实数据库租约过期再由第二个发送者接替。
        assertThrows(Exception.class,this::due);
        var next=takeOver();
        assertTrue(next.fence()>first.fence());
        assertEquals(0,sql.finish(first,"PUBLISHED",null));
        assertEquals(0,sql.finish(first,"READY","TRANSIENT"));
        var wire=DeliveryEnvelope.freeze(batch);
        assertThrows(PublicHttpException.class,()->inbox.accept(new DeliveryEnvelope(wire.payload()+" ",wire.digest())));
        f.jdbc.execute("ALTER TABLE user_behavior ADD CONSTRAINT reject_49 CHECK(item_id<>49)");
        assertThrows(Exception.class,()->inbox.accept(wire));
        assertEquals(0,f.count("user_behavior"));
        assertEquals(0,f.jdbc.queryForObject("SELECT count(*) FROM legacy_inbox_v1.batch",Integer.class));
        f.jdbc.execute("ALTER TABLE user_behavior DROP CONSTRAINT reject_49");
        try(var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<LegacyDelivery.Ack>> results=new ArrayList<>();
            for(int i=0;i<6;i++) results.add(pool.submit(()->inbox.accept(wire)));
            for(var item:results) assertEquals(wire.digest(),item.get(10,TimeUnit.SECONDS).digest());
        }
        var altered=new LegacyDelivery(1,scope,batch.sourceId(),batch.deliveryId(),batch.eventId(),7,"feed","other",
                batch.issuedMs(),"v2",batch.ranking(),batch.slots());
        assertEquals(409,assertThrows(PublicHttpException.class,()->inbox.accept(DeliveryEnvelope.freeze(altered)))
                .getStatusCode().value());
        var replaced=new LegacyDelivery(1,scope,batch.sourceId(),batch.deliveryId(),UUID.randomUUID().toString(),7,
                "feed","rank:actual",batch.issuedMs(),"v2",batch.ranking(),batch.slots());
        assertEquals(409,assertThrows(PublicHttpException.class,()->inbox.accept(DeliveryEnvelope.freeze(replaced)))
                .getStatusCode().value());
        assertEquals(2,f.count("user_behavior"));assertEquals(1,sql.finish(next,"PUBLISHED",null));
        assertThrows(Exception.class,()->engine.update("UPDATE legacy_delivery_v1.batch SET bucket='other'"));
        assertThrows(Exception.class,()->f.jdbc.update("DELETE FROM legacy_inbox_v1.exposure"));
        engine.update("ALTER TABLE legacy_delivery_v1.outbox ADD CONSTRAINT reject_second CHECK(false) NOT VALID");
        assertThrows(Exception.class,this::reserve);
        assertEquals(1,engine.queryForObject("SELECT count(*) FROM legacy_delivery_v1.batch",Integer.class));
        assertEquals(2,engine.queryForObject("SELECT count(*) FROM legacy_delivery_v1.exposure",Integer.class));
    }

    @Test void poisonRetryLimitAndPauseRecoveryPreserveOriginalIdentity() {
        var b=reserve();
        var broken=new LegacyDeliveryRelay(store,m->{throw new IllegalStateException("offline");});
        for(int i=1;i<=8;i++) {
            assertEquals(i==8?PAUSED:RETRY,broken.relayOne());
            if(i<8) due();
        }
        assertEquals(EMPTY,broken.relayOne());
        var event=UUID.fromString(b.eventId());
        assertFalse(broken.resume(event,7));assertTrue(broken.resume(event,8));
        assertFalse(broken.resume(event,8));
        assertEquals(PAUSED,new LegacyDeliveryRelay(store,m->new LegacyDelivery.Ack(scope,b.deliveryId(),"wrong",m.digest())).relayOne());
        assertTrue(broken.resume(event,9));
        engine.update("UPDATE legacy_delivery_v1.binding SET active=false");
        assertThrows(PublicHttpException.class,this::reserve);
        assertEquals(PUBLISHED,new LegacyDeliveryRelay(store,send).relayOne());
        assertEquals(2,f.count("user_behavior"));
    }
}
