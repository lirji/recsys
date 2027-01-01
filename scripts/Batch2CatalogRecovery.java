package com.recsys.advertiser.catalog;

import com.fasterxml.jackson.databind.*;
import com.recsys.advertiser.persistence.mapper.primary.*;
import com.recsys.advertiser.persistence.mapper.derived.AdvertiserItemEmbeddingMapper;
import com.recsys.advertiser.authz.AdvertiserAuthz;
import com.recsys.common.ad.VersionedAdCatalogEvent;
import com.recsys.persistence.spring.SpringSqlSessions;
import com.zaxxer.hikari.HikariDataSource;
import org.apache.kafka.clients.admin.*;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import static com.recsys.advertiser.catalog.CatalogPhysicalTransactionTest.*;
import static com.recsys.advertiser.catalog.CatalogInitializationTest.REDIS;
import static com.recsys.advertiser.catalog.CatalogProtocol.*;

/** 13 只使用本轮隔离分片。每个站重新装配 mapper 和连接，不沿用旧站数据库。 */
public final class Batch2CatalogRecovery {
    final ObjectMapper json=new ObjectMapper().findAndRegisterModules();
    final UUID batch=new UUID(UUID.randomUUID().getMostSignificantBits(),0),erase=UUID.randomUUID();
    final Map<String,Object> fault=new LinkedHashMap<>();
    CatalogStatusApplicationTest test;
    LettuceConnectionFactory connection;

    public static void main(String[] args) throws Exception {
        var host=new Batch2CatalogRecovery();
        try {
            KAFKA.withLabel("recsys.batch2.ad",args[0]).start();
            REDIS.withLabel("recsys.batch2.ad",args[0]).start();
            host.connection=new LettuceConnectionFactory(REDIS.getHost(),REDIS.getMappedPort(6379));
            host.connection.afterPropertiesSet();
            host.connection.start();
            var reader=new BufferedReader(new InputStreamReader(System.in));
            String line;
            while ((line=reader.readLine())!=null) {
                var result=host.stage(host.json.readTree(line));
                System.out.println("BATCH2 "+host.json.writeValueAsString(result));
            }
        } finally {
            host.close();
            if(host.connection!=null) host.connection.destroy();
            REDIS.stop();
            KAFKA.stop();
        }
    }

    HikariDataSource pool(JsonNode db) {
        var ds=new HikariDataSource();
        ds.setJdbcUrl("jdbc:postgresql://127.0.0.1:"+db.path("PGPORT").asInt()+"/"+db.path("PGDATABASE").asText());
        ds.setUsername(db.path("PGUSER").asText());
        ds.setPassword(db.path("PGPASSWORD").asText());
        ds.setMaximumPoolSize(4);
        ds.setConnectionTimeout(3000);
        return ds;
    }

    void close() throws Exception {
        if(test!=null && test.fixture!=null && test.fixture.enrichment!=null) test.fixture.closeReader();
        test=null;
        CatalogPhysicalTransactionTest.close();
        sharded=null;
    }

    void connect(JsonNode shards,boolean initial) throws Exception {
        close();
        ds0=pool(shards.get(0));
        ds1=pool(shards.get(1));
        zero=new JdbcTemplate(ds0);
        one=new JdbcTemplate(ds1);
        if(initial) {
            for (var db:List.of(zero,one)) createBusinessTables(db);
            create(zero,"item","item_id bigint PRIMARY KEY");
            zero.update("INSERT INTO item VALUES(10)");
            create(zero,"item_embedding","item_id bigint PRIMARY KEY,embedding text,model text");
            CatalogSchemaInstaller.install(ds0,0);
            CatalogSchemaInstaller.install(ds1,1);
            try (var admin=Admin.create(Map.of("bootstrap.servers",KAFKA.bootstrap()))) {
                admin.createTopics(List.of(new NewTopic(VersionedAdCatalogEvent.TOPIC,1,(short)1))).all().get(20,TimeUnit.SECONDS);
            }
            kafkaIdentity=CatalogKafkaPublisher.identity(KAFKA.bootstrap());
        }
        sharded=sharding("/sharding-catalog-reliable.yaml");
        var session=new SqlSessionTemplate(SpringSqlSessions.create(sharded,"classpath*:mapper/advertiser/primary/Catalog*.xml"));
        CatalogInitializationTest.session=session;
        CatalogInitializationTest.connection=connection;
        test=new CatalogStatusApplicationTest();
        if(initial) {
            test.prepare();
            zero.update("UPDATE ad SET ad_id=104 WHERE ad_id=103");
            one.update("DELETE FROM ad_creative WHERE ad_id=103");
            test.initialize(false);
            return;
        }
        var fixture=new CatalogInitializationTest();
        test.fixture=fixture;
        fixture.local=session.getMapper(CatalogLocalMapper.class);
        fixture.business=session.getMapper(CatalogBusinessMapper.class);
        var tx=new CatalogLocalTransactions(sharded,fixture.local);
        var codec=new CatalogSnapshotCodec(json);
        var protocol=new CatalogJson(json);
        fixture.outbox=new CatalogOutboxRepository(fixture.local,tx,codec);
        var vectors=new SqlSessionTemplate(SpringSqlSessions.create(ds0,
            "classpath*:mapper/advertiser/derived/AdvertiserItemEmbeddingMapper.xml")).getMapper(AdvertiserItemEmbeddingMapper.class);
        fixture.enrichment=new CatalogEnrichment(vectors,new StringRedisTemplate(connection));
        fixture.binding=new CatalogRuntimeBinding(new CatalogProperties(true,false,false,false,true,SOURCE,"init-test",7),
            fixture.local,json);
        fixture.binding.verify(true);
        test.commands=new CatalogCommandRepository(fixture.local,tx);
        test.steps=new CatalogStepRepository(fixture.local,tx,json);
        test.tasks=session.getMapper(CatalogTaskMapper.class);
        var business=new CatalogBusinessSteps(fixture.business,fixture.local,test.steps,test.commands,fixture.outbox,protocol,codec);
        var fanout=new CatalogFanoutService(fixture.local,test.tasks,fixture.business,tx,business,test.commands,fixture.outbox,
            fixture.enrichment,protocol,codec);
        test.batches=new CatalogStatusBatchService(fixture.local,test.tasks,tx,test.commands,protocol,SOURCE,true,true);
        var authz=new AdvertiserAuthz("disabled",new StaticListableBeanFactory().getBeanProvider(com.lrj.authz.protocol.AuthzEngine.class));
        test.service=new CatalogCommandService(test.commands,business,fixture.enrichment,protocol,authz,null,fanout,test.batches);
    }

    Map<String,String> refs() throws Exception {
        var local=test.fixture.local;
        var versions=List.of(local.schemaChecksum(0),local.schemaChecksum(1),
                             local.statusSchemaChecksum(0),local.statusSchemaChecksum(1));
        var binding=test.fixture.binding.verify(true).stream().map(r ->
            List.of(r.topologyVersion(),r.sourceId().toString(),r.clusterId(),r.topicId(),r.writerManifest())).toList();
        return Map.of("migration",sha256(json.writeValueAsBytes(versions)),
                      "configVersion",sha256(json.writeValueAsBytes(binding)));
    }

    Map<String,String> watermarks() throws Exception {
        var deletions=new ArrayList<>();
        var revoked=new ArrayList<>();
        for(var db:List.of(zero,one)) {
            deletions.addAll(db.queryForList("SELECT ad_id,reserved_version FROM catalog_aggregate WHERE deleted ORDER BY ad_id"));
            revoked.addAll(db.queryForList("SELECT advertiser_id FROM catalog_advertiser_guard WHERE deleted ORDER BY advertiser_id"));
        }
        return Map.of("revocation",sha256(json.writeValueAsBytes(revoked)),
                      "deletion",sha256(json.writeValueAsBytes(deletions)));
    }

    void eraseAd() {
        var key=CommandKey.advertiser(SOURCE,1,erase);
        var mutation=new CatalogMutation(Kind.AD_DELETE,102,null,null,null,null,null,null,null);
        var request=new CatalogFragments.Request(mutation,102L);
        test.commands.admit(new Submission(key,Kind.AD_DELETE,new CatalogJson(json).encode(request),"operator","恢复前删除"));
        if (!test.service.advanceHttp(key).completed()) throw new IllegalStateException("墓碑未落库");
    }

    List<Object> inventory() {
        var rows=new ArrayList<>();
        for(var db:List.of(zero,one)) {
            for(var row:db.queryForList("SELECT a.shard_id,a.ad_id,a.advertiser_id,a.last_materialized_version AS version,"
                    +"a.deleted,o.event_id,o.state FROM catalog_aggregate a JOIN catalog_outbox o ON "
                    +"a.ad_id=o.ad_id AND o.aggregate_version=a.last_materialized_version AND o.purpose='KAFKA' ORDER BY a.ad_id")) {
                rows.add(Map.of("key","ad/"+row.get("ad_id"),"fields",row));
            }
        }
        return rows;
    }

    Map<String,Object> snapshot() {
        var summary=test.batches.query(batch);
        return Map.of("atMs",System.currentTimeMillis(),"id",batch,"state",summary.state(),"counts",summary.counts());
    }

    /** 给定本次运行身份，独立从三条种子和已提交删除推导恢复后的预期版本。 */
    List<Object> expected() {
        var result=new ArrayList<>();
        for(int ad:List.of(102,104,303)) {
            int owner=ad==102?1:ad==104?2:3;
            result.add(Map.of("key","ad/"+ad,"fields",Map.of(
                "shard_id",owner%2,"ad_id",ad,"advertiser_id",owner,"version",2,"deleted",ad==102,
                "event_id",SOURCE+":ad:"+ad+":2","state","PUBLISHED")));
        }
        return result;
    }

    Object stage(JsonNode input) throws Exception {
        var shards=input.path("shards");
        switch(input.path("stage").asText()) {
            case "seed" -> {
                connect(shards,true);
                var config=refs();
                test.batches.submitStatusBatch(batch,List.of(new CatalogStatusBatchService.StatusTarget(2,1,"active"),
                    new CatalogStatusBatchService.StatusTarget(3,1,"paused")),"operator","跨片恢复");
                // 只关闭此宿主到第二片的物理池，13 仍能以独立连接保存两片断点。
                ds1.close();
                fault.put("name","shard_pause");
                try {one.queryForObject("SELECT 1",Integer.class);throw new IllegalStateException("故障未触发");}
                catch(org.springframework.dao.DataAccessException failed) {
                    fault.put("trigger",Map.of("atMs",System.currentTimeMillis(),"shard",1,"error",failed.getClass().getSimpleName()));
                }
                try(var worker=new CatalogWorker(test.fixture.local,test.service,test.steps,null,SOURCE)) {
                    worker.start();
                    await(false);
                    fault.put("observed",snapshot());
                }
                connect(shards,false);
                fault.put("disabled",Map.of("atMs",System.currentTimeMillis(),"backend",
                    one.queryForObject("SELECT pg_backend_pid()::text",String.class)));
                return Map.of("expected",inventory(),"refs",config,"offsets",List.of(),"containers",
                    List.of(KAFKA.getContainerId(),REDIS.getContainerId()),"pid",ProcessHandle.current().pid());
            }
            case "delta" -> {
                eraseAd();
                var result=Map.of("expected",expected(),"watermarks",watermarks(),"commits",List.of(
                    Map.of("commitId",erase,"atMs",System.currentTimeMillis())));
                close();
                return result;
            }
            case "replay" -> {
                connect(shards,false);
                eraseAd();
                if (!test.commands.find(test.batches.key(batch)).completed()) {
                    test.batches.retryTarget(UUID.randomUUID(),batch,3,1,"operator","原号恢复");
                    try(var publisher=new CatalogKafkaPublisher(KAFKA.bootstrap(),kafkaIdentity.clusterId(),kafkaIdentity.topicId());
                        var worker=new CatalogWorker(test.fixture.local,test.service,test.steps,
                            new CatalogRelay(test.fixture.outbox,publisher,SOURCE),SOURCE)) {
                        worker.start();
                        await(true);
                    }
                    fault.put("recovered",snapshot());
                }
                return Map.of("watermarks",watermarks(),"refs",refs());
            }
            case "read" -> {
                var restored=inventory();
                close();
                return Map.of("restored",restored,"resumed",List.of(),"faults",List.of(fault));
            }
            default -> throw new IllegalArgumentException();
        }
    }

    void await(boolean recovered) throws Exception {
        for(int i=0;i<500;i++) {
            var summary=test.batches.query(batch);
            if(!recovered && summary.counts().completed()==1 && summary.counts().paused()==1) return;
            if(recovered && summary.state().equals("COMPLETED") && List.of(zero,one).stream().allMatch(
                db->db.queryForObject("SELECT count(*) FROM catalog_outbox WHERE purpose='KAFKA' AND state<>'PUBLISHED'",
                    Integer.class)==0)) return;
            Thread.sleep(200);
        }
        throw new IllegalStateException("原号未在隔离窗口达到指定阶段");
    }
}
