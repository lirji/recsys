package com.recsys.adserving.grpc;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.ad.*;
import com.recsys.ad.trade.*;
import com.recsys.common.ad.*;
import com.recsys.common.ad.VersionedAdCatalogEvent.*;
import com.recsys.common.ad.pilot.*;
import com.recsys.common.error.*;
import com.recsys.common.personal.PersonalIdentity;
import com.recsys.common.rank.RankedItem;
import com.recsys.persistence.spring.SpringSqlSessions;
import com.recsys.platform.security.AuthProperties;
import com.recsys.proto.pilot.PilotClient;
import com.recsys.proto.pilot.v1.PilotTradeGrpc;
import com.recsys.proto.security.*;
import com.recsys.rank.RankRouter;

import io.grpc.*;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.*;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 真实环回 gRPC、C17 投影、精确竞价、原始回执和投放库同测。仅替换候选、预测和外部读依赖。 */
@Testcontainers
class PilotTradeLoopbackPostgresTest {
    @Container static final PostgreSQLContainer<?> DB=new PostgreSQLContainer<>("postgres:16-alpine");
    static final String SCOPE="rpc-pilot",ENGINE="recsys-rec-engine",ADMIN="recsys-advertiser";
    static final String SECRET=UUID.randomUUID().toString(),HEADER="x-internal-auth";
    static final ObjectMapper JSON=new ObjectMapper().findAndRegisterModules();
    static final PersonalIdentity ACTOR=new PersonalIdentity(SCOPE,"a".repeat(64),"b".repeat(64),"-");
    static final UUID SOURCE=UUID.randomUUID();
    static final PilotConversions.Client PARTNER=new PilotConversions.Client("source","org",7,"c".repeat(64));
    static final PilotFinance.Operator MAKER=new PilotFinance.Operator("1".repeat(64),PilotFinance.Role.MAKER);
    static final PilotFinance.Operator APPROVER=new PilotFinance.Operator("2".repeat(64),PilotFinance.Role.REVIEWER);
    static final PilotFinance.Operator READ=new PilotFinance.Operator("3".repeat(64),PilotFinance.Role.READER);
    static final AdEventLogger LEGACY=mock(AdEventLogger.class);
    static JdbcTemplate jdbc;
    static Server server;
    static ManagedChannel channel;
    static PilotClient engine,admin;
    static PilotDeliveryService local;
    static FinanceCommandService finance;
    static ConversionAttributionService conversions;
    static CampaignProjection books;

    static PilotSettlement payments;
    static final java.util.concurrent.atomic.AtomicBoolean loseIssue=new java.util.concurrent.atomic.AtomicBoolean();

    /** 服务端已提交后吞掉签发应答，只能使用原操作号回查。 */
    private static final ServerInterceptor LOSS=new ServerInterceptor() {
        @Override public <Q,R> ServerCall.Listener<Q> interceptCall(ServerCall<Q,R> call,Metadata headers,
                ServerCallHandler<Q,R> next) {
            if(!"Issue".equals(call.getMethodDescriptor().getBareMethodName()) || !loseIssue.compareAndSet(true,false))
                return next.startCall(call,headers);
            return next.startCall(new ForwardingServerCall.SimpleForwardingServerCall<Q,R>(call) {
                @Override public void sendMessage(R message) {}
                @Override public void close(Status status,Metadata trailers) {
                    super.close(Status.UNAVAILABLE,trailers);
                }
            },headers);
        }
    };

    /** 每个宿主和计费方式有独立库，签发后不改目录和计费规则。 */
    private static void start(CampaignBook.Charge mode) throws Exception {
        String name="pilot_"+UUID.randomUUID().toString().replace("-","");
        var root=new DriverManagerDataSource(DB.getJdbcUrl(),DB.getUsername(),DB.getPassword());
        new JdbcTemplate(root).execute("CREATE DATABASE "+name);
        var ds=new DriverManagerDataSource(DB.getJdbcUrl().replace("/"+DB.getDatabaseName(),"/"+name),DB.getUsername(),DB.getPassword());
        jdbc=new JdbcTemplate(ds);
        for(String file:List.of("finance/V001__journal.sql","ad-pilot/V001__campaign.sql","ad-trial/V001__assignment.sql",
                "ad-pilot/V002__qualification.sql","ad-pilot/V003__conversion.sql")) jdbc.execute(script(file));
        var catalog=script("catalog-projection/V001__catalog_projection.sql");
        jdbc.execute("CREATE TABLE ad_servable(ad_id bigint PRIMARY KEY);CREATE TABLE ad_embedding(ad_id bigint PRIMARY KEY);"
                +"SET recsys.catalog.projection.digest='"+CatalogEventCodec.digest(catalog.getBytes(StandardCharsets.UTF_8))+"';"+catalog);
        var db=new PilotStore(new SqlSessionTemplate(SpringSqlSessions.create(ds,"classpath*:mapper/ad/addb/**/*.xml")),ds,SCOPE);
        seed(mode);
        books=new CampaignProjection(db,SOURCE);
        finance=new FinanceCommandService(db,new IsolatedChannel(db));
        payments=new PilotSettlement(db,books);
        local=new PilotDeliveryService(payments,new AdMixer(new AdProperties()),pipeline(mode)::pilotCandidates,null);
        conversions=new ConversionAttributionService(payments,null);
        var auth=new AuthProperties();
        auth.setInternalSecret(SECRET);
        var api=new PilotTradeGrpcService(auth,SCOPE,ENGINE,ADMIN,local,books,finance,conversions);
        server=NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1",0))
                .addService(ServerInterceptors.intercept(api,LOSS,new InternalAuthGrpcServerInterceptor(HEADER,SECRET,true)))
                .build().start();
        channel=ManagedChannelBuilder.forAddress("127.0.0.1",server.getPort()).usePlaintext().build();
        engine=client(SCOPE,ENGINE,"SERVICE");
        admin=client(SCOPE,ADMIN,"SERVICE");
    }

    private static String script(String name) throws Exception {
        return new ClassPathResource("db/"+name).getContentAsString(StandardCharsets.UTF_8);
    }
    private static PilotClient client(String scope,String actor,String roles) {
        var stub=PilotTradeGrpc.newBlockingStub(channel);
        if(actor!=null) stub=stub.withInterceptors(new InternalAuthGrpcClientInterceptor(HEADER,actor,roles,60,SECRET));
        var target=stub;
        return new PilotClient(scope,()->target);
    }
    @AfterEach void stop() throws Exception {
        if(channel!=null)channel.shutdownNow().awaitTermination(5,TimeUnit.SECONDS);
        if(server!=null)server.shutdownNow().awaitTermination(5,TimeUnit.SECONDS);
    }

    private static void seed(CampaignBook.Charge mode) throws Exception {
        jdbc.update("""
            INSERT INTO catalog_projection_control(singleton,source_id,cluster_id,topic_id,topic_name,group_id,
                state,worker_id,fence,lease_until,error_code)
            VALUES(true,?,'c','t','ad-catalog-v1','g','RUNNING','w',1,clock_timestamp()+interval '10 minutes',NULL)
            """,SOURCE.toString());
        var now=Instant.ofEpochMilli(System.currentTimeMillis());
        var e=new VersionedAdCatalogEvent(1,CatalogEventType.AD_SNAPSHOT,SOURCE,1,VersionedAdCatalogEvent.TOPOLOGY,
                CatalogEventCodec.eventId(SOURCE,18,3),18,7,3,1,UUID.randomUUID(),now,now,
                Lifecycle.PRESENT,true,new Ad(42,"title","/ad",1,"active","approved",null,mode.name(),mode==CampaignBook.Charge.CPA?1d:null,null),
                "active",List.of(new Bidword(13,"movie","EXACT",5,"CPC")),List.of(),
                new Embedding(EmbeddingState.UNKNOWN,42L,null,null,now,EmbeddingReason.MISSING),true,null);
        CatalogEventCodec.validate(e);
        var body=JSON.writeValueAsBytes(e);
        jdbc.update("""
            INSERT INTO catalog_projection(ad_id,source_id,aggregate_version,digest,payload,item_id,deleted)
            VALUES(18,?,3,?,?,42,false)
            """,SOURCE.toString(),CatalogEventCodec.digest(body),body);
        jdbc.update("""
            INSERT INTO finance_v1.account(scope,advertiser_id,currency,traffic,approval,first_day,creating,dispatching,delivering)
            VALUES(?,7,'CNY','ISOLATED','test',?,true,true,true)
            """,SCOPE,LocalDate.now(ZoneId.of("Asia/Shanghai")).toEpochDay());
        jdbc.update("""
            INSERT INTO ad_pilot_v1.member(scope,source,subject,user_id,approval,active)
            VALUES(?,?,?,42,'test',true)
            """,SCOPE,ACTOR.source(),ACTOR.subject());
        jdbc.update("""
            INSERT INTO ad_pilot_v1.placement(scope,source,placement,approval,traffic,charge,keyword,floor_micros,
                per_ad,per_owner,issuing,receiving)
            VALUES(?,?,'flow-v1','test','ISOLATED',?,'movie',1000,10,10,true,true)
            """,SCOPE,ACTOR.source(),mode.name());
        jdbc.update("""
            INSERT INTO ad_pilot_v1.partner(scope,source,organization,advertiser_id,certificate_sha,objective,
             approval,accepting,reading,independent) VALUES(?,'source','org',7,?,'PURCHASE','test',true,true,false)
            """,SCOPE,PARTNER.certificateSha());
    }

    private static AdPipeline pipeline(CampaignBook.Charge mode) {
        var rows=List.of(new AdCandidate(18,42,7,13,1,AdChannel.KW_EXACT,5,1));
        var recall=mock(AdRecallService.class);
        var relevance=mock(RelevanceGate.class);
        var pacing=mock(PacingService.class);
        var targeting=mock(AudienceTargeting.class);
        var rank=mock(RankRouter.class);
        var catalog=mock(AdCatalogReader.class);
        when(catalog.ocpcParams(anyCollection())).thenReturn(Map.of(18L,new AdRepository.OcpcParams(mode.name(),1)));
        when(catalog.titles(anyCollection())).thenReturn(Map.of(18L,"title"));
        when(recall.recall(any())).thenReturn(rows);
        when(relevance.filter(rows)).thenReturn(rows);
        when(relevance.relevance(any())).thenReturn(1d);
        when(targeting.filter(42,rows)).thenReturn(rows);
        when(rank.rank(eq(42L),anyList(),anyString())).thenReturn(List.of(new RankedItem(42,.3,Map.of("pCVR",.5))));
        var cal=mock(Calibrator.class);
        when(cal.calibrate(anyDouble(),anyString())).thenReturn(.25d);
        var cfg=new AdProperties();
        var auction=new BiddingService(cal,pacing,relevance,mock(OcpcBidder.class),mock(ExplorationService.class),
                mock(QualityScoreService.class),cfg);
        var pipe=new AdPipeline(recall,relevance,pacing,auction,LEGACY,catalog,rank,cfg,new SimpleMeterRegistry(),
                mock(AntiFraudService.class),mock(AdEmbeddingSimilarity.class),mock(CreativeSelector.class),targeting,
                mock(GuaranteedDeliveryService.class),mock(DfmCvrService.class),mock(UpliftService.class),
                new UpliftAssignmentService(null,null,cfg),mock(AdOutcomeService.class));
        org.springframework.test.util.ReflectionTestUtils.setField(pipe,"supplier","recsys-ad-serving");
        assertTrue(pipe.pilotCandidates(42,"movie",CampaignBook.Charge.CPA,1000,false).isEmpty());
        verifyNoInteractions(recall);
        when(cal.isCalibrated(anyString())).thenReturn(true);
        return pipe;
    }

    @Test void serviceIdentityAndScopeAreBothMandatory() throws Exception {
        start(CampaignBook.Charge.CPA);
        assertThrows(PublicErrorException.class,()->client(SCOPE,null,null).balance(7,READ));
        assertThrows(PublicErrorException.class,()->client(SCOPE,ADMIN,"ADMIN").balance(7,READ));
        assertThrows(PublicErrorException.class,()->client("other",ADMIN,"SERVICE").balance(7,READ));
        assertThrows(PublicErrorException.class,()->engine.balance(7,READ));
        assertThrows(PublicErrorException.class,()->admin.operation(ACTOR,UUID.randomUUID()));
        assertThrows(PublicErrorException.class,()->client(SCOPE,"unknown","SERVICE").balance(7,READ));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"true,CPA","false,CPA","true,CPC","false,CPC","true,CPM","false,CPM"})
    void fromApprovedCreditToOneSettlement(boolean rpc,CampaignBook.Charge mode) throws Exception {
        start(mode);
        PilotDelivery.Owner delivery=rpc?engine:local;
        PilotConversions.Inbox inbox=rpc?admin:conversions;
        long version=admin.balance(7,READ).version();
        var id=UUID.randomUUID();
        var req=new PilotFinance.Request(PilotFinance.Action.TOP_UP,7,"100","CNY",null,version,"LAB",null,null);
        var created=admin.submit(7,MAKER,id,req);
        assertEquals(created,admin.get(7,MAKER,id));
        assertTrue(created.mine());
        var review=new PilotFinance.Request(PilotFinance.Action.APPROVE,7,created.amount(),"CNY",null,
                admin.balance(7,READ).version(),"CHECK",id,created.conditionSha());
        admin.submit(7,APPROVER,UUID.randomUUID(),review);
        assertEquals(1,finance.drain(5));
        assertEquals("100.000000",admin.balance(7,READ).posted());
        assertEquals(List.of(id),admin.commands(7,READ,null,5).items().stream()
                .map(PilotFinance.Receipt::commandId).toList());
        var pub=UUID.randomUUID();
        var book=new CampaignBook(SCOPE,SOURCE,7,1,pub,1,"50",true,
                List.of(new CampaignBook.Campaign(11,"计划",CampaignBook.Objective.TRAFFIC,1,253402300799000L,
                        "Asia/Shanghai","50",CampaignBook.State.ACTIVE,1)),
                List.of(new CampaignBook.Group(21,11,"组",null,mode,0,24,"20",CampaignBook.State.ACTIVE,1)),
                List.of(new CampaignBook.Binding(18,21,42,3,1)));
        byte[] body=JSON.writeValueAsBytes(book);
        var message=new CampaignBook.PublisherMessage(SCOPE,SOURCE,7,1,pub,CatalogEventCodec.digest(body),body);
        assertEquals(admin.publish(message),admin.publish(message));
        var op=UUID.randomUUID();
        var request=new PilotDelivery.Request("flow-v1","FEED",3,UUID.randomUUID());
        var ctx=new PilotDelivery.Context(List.of(91L,92L,93L),System.currentTimeMillis()+120000);
        if(rpc) {
            loseIssue.set(true);
            assertThrows(PublicErrorException.class,()->delivery.issue(ACTOR,op,request,ctx));
            assertFalse(loseIssue.get());
        }
        var view=rpc?delivery.operation(ACTOR,op):delivery.issue(ACTOR,op,request,ctx);
        assertEquals(PilotDelivery.Status.HELD,view.status());
        assertEquals(view,delivery.operation(ACTOR,op));
        assertEquals(view,delivery.issue(ACTOR,op,request,ctx));
        assertThrows(PublicErrorException.class,()->delivery.operation(
                new PersonalIdentity(SCOPE,"9".repeat(64),ACTOR.source(),"-"),op));
        var slot=view.slots().stream().filter(PilotDelivery.Slot::sponsored).findFirst().orElseThrow();
        assertEquals("42",slot.itemId());
        var charge=new java.math.BigDecimal(admin.balance(7,READ).held());
        assertTrue(charge.signum()>0);
        Thread.sleep(1100);
        long now=System.currentTimeMillis();
        var proof=new PilotDelivery.ReceiptRequest(view.qualificationRef(),PilotDelivery.Kind.VISIBLE,
                slot.position(),5000,1000,false);
        var event=UUID.randomUUID();
        var order=new PilotConversions.Request("e".repeat(64),null,ACTOR.subject(),"PURCHASE",now,
                "10","CNY",view.qualificationRef(),null,null);
        boolean cpa=mode==CampaignBook.Charge.CPA;
        if(mode==CampaignBook.Charge.CPC) assertFalse(delivery.receive(ACTOR,UUID.randomUUID(),
                new PilotDelivery.ReceiptRequest(view.qualificationRef(),PilotDelivery.Kind.CLICK,slot.position(),0,0,false)).accepted());
        var received=cpa?inbox.receive(PARTNER,event,order):null;
        if(cpa) assertEquals(received,inbox.query(PARTNER,event));
        var cmd=UUID.randomUUID();
        var ack=delivery.receive(ACTOR,cmd,proof);
        assertTrue(ack.accepted());
        assertEquals(ack,delivery.receipt(ACTOR,cmd));
        if(cpa) {
            assertEquals("WAITING",received.settlement());
            Thread.sleep(Math.clamp(received.nextCheckAt()-System.currentTimeMillis()+20,0L,2000L));
            assertEquals(1,conversions.drain(10));
            assertEquals("CHARGED",inbox.query(PARTNER,event).settlement());
            assertEquals(PilotDelivery.Status.CHARGED,delivery.receipt(ACTOR,cmd).status());
            var page=admin.results(7,null,now-5000,now+5000,5);
            var row=page.items().getFirst();
            assertEquals(row,admin.detail(7,row.id()));
            assertEquals("CHARGED",inbox.receive(PARTNER,event,order).settlement());
        } else if(mode==CampaignBook.Charge.CPC) {
            var click=new PilotDelivery.ReceiptRequest(view.qualificationRef(),PilotDelivery.Kind.CLICK,slot.position(),0,0,false);
            var barrier=new java.util.concurrent.CyclicBarrier(6);
            try(var pool=java.util.concurrent.Executors.newFixedThreadPool(6)) {
                var jobs=java.util.stream.IntStream.range(0,6).mapToObj(i->pool.submit(()->{
                    barrier.await(5,TimeUnit.SECONDS);
                    return delivery.receive(ACTOR,UUID.randomUUID(),click).accepted();
                })).toList();
                int winners=0;
                for(var job:jobs) if(job.get(15,TimeUnit.SECONDS)) winners++;
                assertEquals(1,winners);
            }
        }
        assertEquals(PilotDelivery.Status.CHARGED,delivery.operation(ACTOR,op).status());
        assertEquals(PilotDelivery.Status.CHARGED,delivery.receive(ACTOR,cmd,proof).status());
        assertEquals(2,admin.entries(7,READ,null,10).items().size());
        assertEquals("0.000000",admin.balance(7,READ).held());
        assertEquals(new java.math.BigDecimal("100").subtract(charge).toPlainString(),admin.balance(7,READ).posted());
        assertTrue(admin.statements(7,READ,null,10).items().isEmpty());
        var sent=new HashMap<String,byte[]>();
        assertEquals(3,payments.deliver(10,(key,bytes)->assertNull(sent.put(key,bytes))));
        assertEquals(0,payments.deliver(10,(key,bytes)->fail()));
        long micros=charge.movePointRight(6).longValueExact();
        assertEquals(3,jdbc.queryForObject("SELECT count(*) FROM ad_pilot_v1.budget WHERE held=0 AND charged=?",Integer.class,micros));
        var audit=jdbc.queryForMap("""
                SELECT q.op_id,q.ref,q.advertiser_id,q.campaign_id,q.group_id,q.day_id,q.charge,q.position_no,
                    q.amount,q.visible_ms,q.state,q.settlement,j.amount AS journal,j.day_id AS posting_day,
                    m.posted,m.held AS released_hold,o.event_id,o.sent_ms,(q.amount-j.amount) AS delta
                FROM ad_pilot_v1.qualification q
                JOIN finance_v1.journal j ON j.scope=q.scope AND j.entry_id=q.settlement
                JOIN finance_v1.movement m ON m.scope=q.scope AND m.ref=q.settlement AND m.kind='CHARGE'
                JOIN ad_pilot_v1.outbox o ON o.scope=q.scope AND o.ref=q.ref AND o.kind='CHARGE'
                WHERE q.op_id=?
                """,op.toString());
        assertEquals(micros,audit.get("journal"));
        assertEquals(-micros,audit.get("posted"));
        assertEquals(-micros,audit.get("released_hold"));
        assertEquals(0L,audit.get("delta"));
        assertNotNull(audit.get("sent_ms"));
        assertNotNull(audit.get("visible_ms"));
        System.out.println("S1 "+JSON.writeValueAsString(Map.of("rpc",rpc,"audit",audit,
                "balance",admin.balance(7,READ).posted(),"held",admin.balance(7,READ).held(),
                "events",sent.keySet(),"receipt",cmd,"order",cpa?event.toString():"")));
        verifyNoInteractions(LEGACY);
    }
}
