package com.recsys.advertiser.catalog;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.advertiser.persistence.mapper.primary.*;
import com.recsys.common.ad.pilot.CampaignBook.*;
import com.recsys.common.error.PublicErrorException;
import com.recsys.persistence.spring.SpringSqlSessions;
import com.zaxxer.hikari.HikariDataSource;
import org.apache.shardingsphere.driver.api.yaml.YamlShardingSphereDataSourceFactory;
import org.junit.jupiter.api.*;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;

import javax.sql.DataSource;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static com.recsys.advertiser.catalog.CatalogPhysicalTransactionTest.*;
import static org.junit.jupiter.api.Assertions.*;

/** 同一隔离 PostgreSQL 内两套物理数据库，实际加载可靠分片配置和三版迁移。 */
@Testcontainers
class CampaignPostgresTest {
    @Container static final PostgreSQLContainer<?> DB=new PostgreSQLContainer<>("postgres:16-alpine");
    static final UUID CATALOG=UUID.randomUUID();
    static final JdbcTemplate[] shards=new JdbcTemplate[2];
    static DataSource routing;
    static SqlSessionTemplate sessions;
    final String scope=UUID.randomUUID().toString();
    final AtomicBoolean lose=new AtomicBoolean();
    final AtomicBoolean wrong=new AtomicBoolean();
    final ConcurrentMap<UUID,String> published=new ConcurrentHashMap<>();
    CampaignService service;

    @BeforeAll static void databases() throws Exception {
        var a=source(DB);
        new JdbcTemplate(a).execute("CREATE DATABASE other_shard");
        var b=new HikariDataSource();
        b.setJdbcUrl(DB.getJdbcUrl().replace("/"+DB.getDatabaseName(),"/other_shard"));
        b.setUsername(DB.getUsername());
        b.setPassword(DB.getPassword());
        b.setMaximumPoolSize(4);
        for(int i=0;i<2;i++) {
            var physical=i==0?a:b;
            var db=new JdbcTemplate(physical);
            shards[i]=db;
            createBusinessTables(db);
            if(i==0) {
                db.execute(resource("/db/ad-report/V001__isolated_daily.sql"));
                db.execute("CREATE TABLE item(item_id bigint PRIMARY KEY)");
                db.execute("CREATE TABLE item_embedding(item_id bigint PRIMARY KEY,embedding text,model text)");
            }
            CatalogSchemaInstaller.install(physical,i);
            CatalogSchemaInstaller.install(physical,i);
            long owner=i+2L;
            db.update("INSERT INTO advertiser VALUES(?,'isolated',100,'active')",owner);
            db.update("INSERT INTO ad(ad_id,advertiser_id,item_id,title,landing_url,quality_score,status,review_status,optimization_type) VALUES(?,?,9,'hero','/landing',1,'active','approved','CPC')",200+i,owner);
            db.update("UPDATE catalog_shard_control SET source_id=?,mode='ACTIVE',initialization_ready=true,topology_version=?",
                    CATALOG,CatalogProtocol.TOPOLOGY);
            db.update("INSERT INTO catalog_advertiser_guard(shard_id,advertiser_id) VALUES(?,?)",i,owner);
            db.update("INSERT INTO catalog_aggregate(shard_id,ad_id,advertiser_id,reserved_version,last_materialized_version) VALUES(?,?,?,3,3)",i,200+i,owner);
        }
        String yaml=resource("/sharding-catalog-reliable.yaml");
        routing=YamlShardingSphereDataSourceFactory.createDataSource(Map.of("ds_0",a,"ds_1",b),
                bytes(yaml.substring(yaml.indexOf("\nrules:")+1).replace("$${CATALOG_WRITER_ID::0}","16")));
        sessions=new SqlSessionTemplate(SpringSqlSessions.create(routing,"classpath*:mapper/advertiser/primary/*.xml"));
    }

    @Test void isolatedDailyReportRejectsRevokedDownload() throws Exception {
        var date=java.time.LocalDate.of(2026,12,31);
        for(long owner:List.of(2L,3L))shards[0].update("INSERT INTO isolated_ad_day VALUES(?, 'D1', ?, ?, 200,'CNY',4,1,1,?,7)",scope,owner,date,owner==2?123:-90);
        var access=org.mockito.Mockito.mock(com.recsys.advertiser.pilot.PilotAccess.class);
        org.mockito.Mockito.when(access.require(2,"finance_read",false)).thenReturn("reader");
        var controller=new com.recsys.advertiser.pilot.DailyReportController(access,
                sessions.getMapper(com.recsys.advertiser.persistence.mapper.primary.AdvertiserMapper.class),scope,"D1","reader");
        var params=new org.springframework.util.LinkedMultiValueMap<String,String>();
        var rows=controller.read(2,date,date,200L,"D1",params).getBody().rows();
        assertEquals(1,rows.size());
        assertEquals("123",rows.getFirst().postedFen());
        assertEquals("7",rows.getFirst().pendingFen());
        assertTrue(controller.read(2,date.minusDays(1),date.minusDays(1),null,null,params).getBody().rows().isEmpty());
        org.mockito.Mockito.when(access.require(2,"finance_read",false)).thenReturn("other");
        assertThrows(com.recsys.platform.web.PublicHttpException.class,()->controller.read(2,date,date,200L,"D1",params));
    }

    @AfterAll static void close() throws Exception {if(routing instanceof AutoCloseable c)c.close();}

    @BeforeEach void start() {
        service=service(true);
    }

    private CampaignService service(boolean create) {
        var local=sessions.getMapper(CatalogLocalMapper.class);
        return new CampaignService(scope,new CatalogProperties(true,create,false,false,false,CATALOG,"lab",16),
                new CatalogLocalTransactions(routing,local),local,sessions.getMapper(CatalogBusinessMapper.class),
                sessions.getMapper(CampaignMapper.class),sessions.getMapper(CatalogTaskMapper.class),
                new CatalogJson(new ObjectMapper()),msg->{
                    assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
                    assertEquals(CatalogProtocol.sha256(msg.snapshot()),msg.digest());
                    var first=published.putIfAbsent(msg.commandId(),msg.digest());
                    if(first!=null) assertEquals(first,msg.digest());
                    if(lose.get()) throw new IllegalStateException("ack");
                    return new Confirmation(msg.advertiserId(),msg.version(),msg.commandId(),wrong.get()?"wrong":msg.digest());
                });
    }

    private static Request plan(long id,String zone) {
        return new Request(Action.CREATE,Kind.CAMPAIGN,id,null,0,null,null,
                new Change("年末计划",Objective.TRAFFIC,1L,253402300799000L,zone,"20",null,null,null,null));
    }
    private static Request state(long id,Action action,long version) {
        return new Request(action,Kind.CAMPAIGN,id,null,version,null,null,null);
    }
    private static Request group() {
        return new Request(Action.CREATE,Kind.GROUP,21,11L,0,2L,null,
                new Change("测试组",null,null,null,null,"10",null,Charge.CPC,0,24));
    }
    private static Request bind(long ad,long version) {
        return new Request(Action.BIND,Kind.AD,ad,21L,0,2L,version,null);
    }
    private Receipt submit(long owner,Request request) {
        return service.submit(owner,"owner",UUID.randomUUID(),request);
    }
    private void setup(long id) {
        submit(id,plan(11,"Asia/Shanghai"));
        submit(id,state(11,Action.ACTIVATE,1));
        submit(id,group());
        submit(id,new Request(Action.ACTIVATE,Kind.GROUP,21,11L,1,2L,null,null));
    }

    @Test void absentGroupLimitInheritsParentWhileUnboundAdsStayOut() {
        submit(3,plan(11,"Asia/Shanghai"));
        submit(3,state(11,Action.ACTIVATE,1));
        submit(3,new Request(Action.CREATE,Kind.GROUP,21,11L,0,2L,null,
                new Change("继承组",null,null,null,null,null,null,Charge.CPC,0,24)));
        submit(3,new Request(Action.ACTIVATE,Kind.GROUP,21,11L,1,2L,null,null));
        submit(3,bind(201,3));
        var book=service.effective(3,5);
        var selected=book.effective(201,Charge.CPC,null,1000,5).orElseThrow();
        assertEquals(20000000L,selected.campaignLimit());
        assertEquals(selected.campaignLimit(),selected.groupLimit());
        assertTrue(book.effective(202,Charge.CPC,null,1000,5).isEmpty());
    }

    @Test void ownershipVersionsParentPauseAndOnlyOneBinding() {
        assertThrows(PublicErrorException.class,()->submit(3,plan(11,"UTC")));
        setup(3);
        assertThrows(PublicErrorException.class,()->submit(2,group()));
        assertThrows(PublicErrorException.class,()->submit(3,bind(200,3)));
        assertThrows(PublicErrorException.class,()->submit(3,bind(201,4)));
        assertEquals(Phase.EFFECTIVE,submit(3,bind(201,3)).phase());
        assertThrows(PublicErrorException.class,()->submit(3,bind(201,3)));
        assertEquals(1,shards[1].queryForObject("SELECT count(*) FROM campaign_ad WHERE scope_code=?",Integer.class,scope));
        assertEquals(0,shards[0].queryForObject("SELECT count(*) FROM campaign_plan WHERE scope_code=?",Integer.class,scope));
        assertTrue(service.effective(3,5).effective(201,Charge.CPC,null,1000,5).isPresent());
        assertTrue(service.effective(3,5).effective(201,Charge.CPA,null,1000,5).isEmpty());
        submit(3,state(11,Action.PAUSE,2));
        var state=service.page(3,Kind.GROUP,11L,null,null,0,10,true).items().getFirst();
        assertFalse(state.effective());
        assertEquals(List.of("CAMPAIGN_PAUSED"),state.restrictions());
        assertEquals(State.ACTIVE,((Group)state.item()).state());
        assertEquals(state,service.page(3,Kind.GROUP,11L,21L,null,0,1,true).items().getFirst());
        assertThrows(PublicErrorException.class,()->service.page(3,Kind.GROUP,12L,21L,null,0,1,true));
        assertThrows(PublicErrorException.class,()->service.page(3,Kind.GROUP,11L,22L,null,0,1,true));
        submit(3,new Request(Action.PAUSE,Kind.GROUP,21,11L,2,3L,null,null));
        submit(3,state(11,Action.ACTIVATE,3));
        assertTrue(service.effective(3,8).effective(201,Charge.CPC,null,1000,5).isEmpty());
        assertThrows(PublicErrorException.class,()->service.effective(3,7));
        var ad=service.page(3,Kind.AD,21L,null,null,0,10,false).items().getFirst();
        assertTrue(ad.restrictions().contains("GROUP_PAUSED"));
        assertTrue(ad.allowedActions().isEmpty());
        submit(3,state(11,Action.PAUSE,4));
        submit(3,state(11,Action.ARCHIVE,5));
        assertThrows(PublicErrorException.class,()->submit(3,state(11,Action.ACTIVATE,6)));
    }

    @Test void ackLossRestartWrongDigestAndRepeatedOriginalCommand() {
        var id=UUID.randomUUID();
        var request=plan(22,"Asia/Shanghai");
        lose.set(true);
        var pending=service.submit(2,"maker",id,request);
        assertEquals(Phase.PENDING,pending.phase());
        assertThrows(PublicErrorException.class,()->submit(2,plan(11,"Asia/Shanghai")));
        assertThrows(PublicErrorException.class,()->service.submit(2,"other",id,request));
        assertThrows(PublicErrorException.class,()->service.submit(2,"maker",id,plan(12,"Asia/Shanghai")));
        lose.set(false);
        wrong.set(true);
        var restored=service(false);
        assertEquals(0,restored.drain(10));
        assertThrows(PublicErrorException.class,()->restored.effective(2,1));
        wrong.set(false);
        assertEquals(1,restored.drain(10));
        assertEquals(Phase.EFFECTIVE,restored.get(2,id).phase());
        assertEquals(restored.get(2,id),restored.submit(2,"maker",id,request));
        assertEquals(1,published.size());
        assertThrows(PublicErrorException.class,()->restored.submit(2,"maker",UUID.randomUUID(),request));
        assertThrows(DataAccessException.class,()->shards[0].update("DELETE FROM campaign_receipt WHERE scope_code=?",scope));
        assertThrows(PublicErrorException.class,()->restored.get(3,id));
    }

    @Test void competingCommandsCheckTheOriginalVersionAndStableCursor() throws Exception {
        submit(2,plan(11,"Asia/Shanghai"));
        var start=new CountDownLatch(1);
        try(var pool=Executors.newFixedThreadPool(2)) {
            Callable<Boolean> attempt=()->{
                start.await();
                try {submit(2,state(11,Action.ACTIVATE,1));return true;}
                catch(PublicErrorException stale) {return false;}
            };
            var one=pool.submit(attempt);
            var two=pool.submit(attempt);
            start.countDown();
            assertNotEquals(one.get(10,TimeUnit.SECONDS),two.get(10,TimeUnit.SECONDS));
        }
        submit(2,plan(15,"Asia/Shanghai"));
        var first=service.page(2,Kind.CAMPAIGN,null,null,null,0,1,true);
        assertEquals(11L,first.nextCursor());
        var second=service.page(2,Kind.CAMPAIGN,null,null,null,first.nextCursor(),1,true);
        assertNull(second.nextCursor());
        assertEquals(15,((Campaign)second.items().getFirst().item()).id());
    }
}
