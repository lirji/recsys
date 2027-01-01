package com.recsys.advertiser.catalog;

import com.fasterxml.jackson.databind.*;
import com.recsys.adserving.catalog.projection.*;
import com.recsys.common.ad.*;
import com.recsys.persistence.spring.SpringSqlSessions;
import com.sun.net.httpserver.HttpServer;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.testcontainers.containers.*;
import org.testcontainers.utility.DockerImageName;

import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;
import static com.recsys.advertiser.catalog.CatalogPhysicalTransactionTest.*;
import static com.recsys.advertiser.catalog.CatalogInitializationTest.REDIS;
import static com.recsys.advertiser.catalog.CatalogProtocol.*;

/** 独占两个目录库和一个投影库，复用产品进程、初始化、投影和批次实现。 */
public final class Batch2CatalogHost {
    final CatalogStatusApplicationTest test = new CatalogStatusApplicationTest();
    final PostgreSQLContainer<?> serving = new PostgreSQLContainer<>(
        DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres"));
    final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    volatile int grants = 4;
    HttpServer auth;
    CatalogKafkaProjection consumer;
    CatalogProjectionStore store;
    CatalogRedisProjection redisWriter;
    StringRedisTemplate redis;
    CatalogApplicationTest.Running server;
    JdbcTemplate replica;
    String tag;

    /** 测试容器先打标，意外退出时可按本次运行号复核。 */
    public static void main(String[] args) throws Exception {
        new Batch2CatalogHost().run(args);
    }

    void run(String[] args) throws Exception {
        tag = args[2];
        test.directory = Path.of(args[1]);
        var containers = List.<GenericContainer<?>>of(ZERO, ONE, KAFKA, REDIS, serving);
        try {
            for (var c: containers) c.withLabel("recsys.batch2.ad", tag).start();
            CatalogStatusApplicationTest.startFixture();
            try {
                test.prepare();
                create(zero, "ad_embedding", "ad_id bigint PRIMARY KEY");
                if (args[0].equals("17/owner")) seed();
                if (args[0].equals("17/fanout")) {
                    // 健康主的孩子也放在健康片，另一片下线时仍应完成原目标。
                    zero.update("INSERT INTO advertiser VALUES(4,'empty',100,'active')");
                    zero.update("UPDATE ad SET ad_id=104 WHERE ad_id=103");
                    one.update("DELETE FROM ad_creative WHERE ad_id=103");
                }
                test.initialize(false);
                startProjection();
                authorize();
                switch (args[0]) {
                    case "17/topology" -> topology();
                    case "17/owner" -> owners();
                    case "17/fanout" -> fanout();
                    default -> throw new IllegalArgumentException();
                }
            } finally {
                if (consumer != null) consumer.close();
                if (auth != null) auth.stop(0);
                if (test.app != null && test.app.fixture != null) test.stop();
                CatalogStatusApplicationTest.closeFixture();
            }
        } finally {
            for (var c: containers.reversed()) c.stop();
        }
    }

    void emit(String stage, Object... pairs) throws Exception {
        var body = new LinkedHashMap<String,Object>();
        body.put("target", tag);
        body.put("source", SOURCE);
        for (int i=0; i<pairs.length; i+=2) body.put((String)pairs[i],pairs[i+1]);
        System.out.println("BATCH2 "+json.writeValueAsString(List.of(stage, body)));
    }

    static void await(BooleanSupplier condition, int seconds) throws Exception {
        long deadline = System.nanoTime()+TimeUnit.SECONDS.toNanos(seconds);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime()>deadline) throw new IllegalStateException("等待业务事实超时");
            Thread.sleep(150);
        }
    }

    /** 独立回环权限协议夹具，仅用于控制 5000 与 5001 的边界。真实登录由 14 验证。 */
    void authorize() throws Exception {
        auth = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        auth.createContext("/v1/", x -> {
            try (x) {
                var input = json.readTree(x.getRequestBody());
                var response = switch(x.getRequestURI().getPath()) {
                    case "/v1/check" -> Map.of("allowed",true);
                    case "/v1/relationships" -> Map.of("token","fixture");
                    case "/v1/lookup-resources" -> Map.of("resourceIds",IntStream.rangeClosed(1,grants)
                        .mapToObj(Integer::toString).toList());
                    case "/v1/check-bulk" -> {
                        var rows = new ArrayList<>();
                        input.path("resources").forEach(r -> rows.add(Map.of("resource",r,"allowed",true)));
                        yield Map.of("results",rows);
                    }
                    default -> Map.of();
                };
                byte[] bytes=json.writeValueAsBytes(response);
                x.sendResponseHeaders(200,bytes.length);
                x.getResponseBody().write(bytes);
            }
        });
        auth.start();
    }

    void start(boolean open) throws Exception {
        server = test.app.start("http-a",false,false,open,true,Map.of("AD_CATALOG_PAGES","true",
            "AUTHZ_SERVER_URL","http://127.0.0.1:"+auth.getAddress().getPort()));
    }

    JsonNode get(String path,String actor) throws Exception {
        var result=test.app.call(server,"GET","/api/advertiser"+path,null,actor,"ADVERTISER",null);
        var value=json.createObjectNode().put("code",result.statusCode());
        value.set("body",json.readTree(result.body()));
        return value;
    }

    void startProjection() throws Exception {
        var ds=new DriverManagerDataSource(serving.getJdbcUrl(),serving.getUsername(),serving.getPassword());
        replica=new JdbcTemplate(ds);
        new ResourceDatabasePopulator(new ClassPathResource("db/bootstrap/ad-serving-catalog.sql")).execute(ds);
        store=new CatalogProjectionStore(new SqlSessionTemplate(SpringSqlSessions.create(ds,
            "classpath*:mapper/adserving/addb/*.xml")),json);
        store.install();
        redis=new StringRedisTemplate(CatalogInitializationTest.connection);
        redisWriter=new CatalogRedisProjection(store,redis);
        var props=Map.<String,Object>of("bootstrap.servers",KAFKA.bootstrap(),"group.id",tag,
            "enable.auto.commit",false,"auto.offset.reset","none","max.poll.records",10,
            "default.api.timeout.ms",5000,"key.deserializer","org.apache.kafka.common.serialization.ByteArrayDeserializer",
            "value.deserializer","org.apache.kafka.common.serialization.ByteArrayDeserializer");
        consumer=new CatalogKafkaProjection(store,redisWriter,Admin.create(Map.of("bootstrap.servers",KAFKA.bootstrap())),
            () -> new KafkaConsumer<>(props),VersionedAdCatalogEvent.TOPIC,tag);
        consumer.initialize(UUID.randomUUID(),SOURCE,"双片初始事件","owner","隔离验证");
        consumer.start();
        drain();
    }

    void drain() throws Exception {
        long end=consumer.observe().partitions().getFirst().end();
        await(() -> store.positions().getFirst().nextOffset()==end,60);
        for (int n=0; n<500 && redisWriter.advance(); n++) { /* 有界排空 */ }
    }

    List<Object> shards() {
        var result=new ArrayList<>();
        for (var db: List.of(zero,one)) {
            var row=db.queryForMap("SELECT shard_id,source_id,topology_version,mode,initialization_ready,"
                +"topic_id,cluster_id,topic_name,writer_manifest::text AS writers,"
                +"(SELECT system_identifier::text FROM pg_control_system()) AS system FROM catalog_shard_control");
            row.put("checksums",db.queryForList("SELECT script_sha256 FROM advertiser_catalog_schema_history ORDER BY version",String.class));
            row.put("resources",IntStream.rangeClosed(1,3).mapToObj(CatalogSchemaInstaller::checksum).toList());
            result.add(row);
        }
        return result;
    }

    /** 每一版原始事件保留摘要，最新版本另以独立投影和 Redis 读数核对。 */
    List<Object> diff() {
        var rows=new ArrayList<>();
        for (var db: List.of(zero,one)) {
            for (var e: db.queryForList("SELECT shard_id,ad_id,aggregate_version,command_id,event_id,payload_sha256,"
                    +"state,attempts,fence,broker_offset FROM catalog_outbox WHERE purpose='KAFKA' ORDER BY ad_id,aggregate_version")) {
                long id=((Number)e.get("ad_id")).longValue();
                var p=store.projection(id);
                e.put("digest",p.digest());
                e.put("version",p.aggregateVersion());
                e.put("deleted",p.deleted());
                e.put("redis",redis.opsForValue().get(CatalogRedisProjection.VERSION_PREFIX+SOURCE+":"+id));
                e.put("serving",replica.queryForList("SELECT advertiser_id FROM ad_servable WHERE ad_id=?",Long.class,id));
                e.put("authority",db.queryForList("SELECT advertiser_id FROM ad WHERE ad_id=?",Long.class,id));
                rows.add(e);
            }
        }
        return rows;
    }

    void topology() throws Exception {
        start(false);
        emit("ready","shards",shards(),"node",server.state(),"cap",get("/catalog-capabilities","owner"),
             "query",get("/1/catalog-commands/"+UUID.randomUUID(),"owner"));
        server.process().destroy();
        if (!server.process().waitFor(15,TimeUnit.SECONDS)) throw new IllegalStateException();
        start(true);
        emit("observed","cap",get("/catalog-capabilities","owner"),"node",server.state(),
             "lease",store.control(),"offsets",store.positions(),"diff",diff(),"quarantine",store.quarantinedCount());
    }

    void seed() {
        for (int o=4;o<=12;o++) (o%2==0?zero:one).update("INSERT INTO advertiser VALUES(?,'owner',100,'active')",o);
        for (int o=1;o<=4;o++) {
            for (int i=(o==4?0:1);i<12;i++) {
                (o%2==0?zero:one).update("INSERT INTO ad(ad_id,advertiser_id,item_id,title,landing_url,"
                    +"quality_score,status,review_status,optimization_type) VALUES(?,?,10,'page','/page',1,'active',?,'CPC')",
                    o*1000+i,o,i%2==0?"approved":"rejected");
            }
        }
    }

    JsonNode write(List<Object> writes,String method,String path,String body) throws Exception {
        var command=UUID.randomUUID();
        var result=test.app.call(server,method,"/api/advertiser"+path,body,"owner","ADMIN",command);
        var query=get("/1/catalog-commands/"+command,"owner");
        writes.add(Map.of("method",method,"path",path,"command",command,"code",result.statusCode(),"query",query));
        return json.readTree(result.body());
    }

    void owners() throws Exception {
        start(true);
        var facts=new ArrayList<>();
        for (int i=0;i<2;i++) facts.addAll((i==0?zero:one).queryForList(
            "SELECT ?::int AS shard,advertiser_id AS owner,ad_id AS ad,review_status AS review FROM ad",i));
        emit("ready","facts",facts,"cap",get("/catalog-capabilities","owner"));
        var pages=new ArrayList<>();
        for (int o=1;o<=4;o++) {
            var path="/"+o+"/ad/search?limit=10";
            var actor="user"+o;
            var first=get(path,actor);
            var more=path+"&cursor="+first.at("/body/nextCursor").asText();
            var second=get(more,actor);
            pages.add(List.of(first,second,get(more+"&status=active",actor),get(path+"&cursor="+UUID.randomUUID(),actor)));
        }
        grants=5000;
        var accepted=get("/search?limit=10","owner");
        grants=5001;
        var rejected=get("/search?limit=10","owner");
        grants=12;
        var revoked=get("/search?limit=10&cursor="+accepted.at("/body/nextCursor").asText(),"owner");
        var changed=get("/1/ad/search?limit=10","changed");
        String cursor=changed.at("/body/nextCursor").asText();
        var writes=new ArrayList<Object>();
        write(writes,"PUT","/ad/1011","{\"title\":\"refresh\"}");
        var stale=get("/1/ad/search?limit=10&cursor="+cursor,"changed");
        write(writes,"PUT","/1","{\"name\":\"owner-updated\"}");
        var ad=write(writes,"POST","/1/ad","{\"itemId\":10,\"title\":\"sample\",\"qualityScore\":1,\"optimizationType\":\"CPC\"}");
        write(writes,"DELETE","/ad/"+ad.path("adId").asText(),null);
        var word=write(writes,"POST","/ad/102/bidword","{\"keyword\":\"example\",\"bid\":2}").path("id").asText();
        write(writes,"PUT","/bidword/"+word,"{\"bid\":3}");
        write(writes,"DELETE","/bidword/"+word,null);
        var creative=write(writes,"POST","/ad/102/creative","{\"title\":\"fixture\"}").path("creativeId").asText();
        write(writes,"PUT","/creative/"+creative,"{\"status\":\"paused\"}");
        write(writes,"DELETE","/creative/"+creative,null);
        write(writes,"PUT","/ad/102/status?status=paused",null);
        write(writes,"POST","/ad/102/review?decision=reject&reason=fixture",null);
        write(writes,"POST","/ad/102/submit-review",null);
        var cmd=UUID.randomUUID();
        var path="/api/advertiser/ad/102";
        var code=test.app.call(server,"PUT",path,"{\"title\":\"edited\"}","owner","ADVERTISER",cmd).statusCode();
        var root=UUID.randomUUID();
        var create=test.app.call(server,"POST","/api/advertiser","{\"name\":\"fixture\",\"dailyBudget\":10}","owner","ADMIN",root);
        emit("observed","pages",pages,"revoked",revoked,"stale",stale,"writes",writes,"limit",accepted,"overflow",rejected,"update",code,
             "regular",get("/1/catalog-commands/"+cmd,"owner"),"root",create.statusCode(),
             "created",get("/catalog-commands/"+root,"owner"));
    }

    Map<String,Object> snapshot(UUID id) {
        var row=test.commands.find(test.batches.key(id));
        return Map.of("id",id,"state",test.batches.query(id).state(),"fence",row.fence(),
            "round",row.round(),"targets",test.batches.targets(id,-1));
    }

    List<Map<String,Object>> child(JdbcTemplate db,UUID id) {
        return db.queryForList("SELECT c.command_id,c.state,c.fence,c.round,o.event_id,o.payload_sha256,"
            +"o.write_txid FROM catalog_command c JOIN catalog_outbox o ON o.command_id=c.command_id "
            +"WHERE c.command_id=? AND o.purpose='KAFKA'",id);
    }

    /** 最后一次领取后退出。先观察自然过期和暂停，再按原目标、轮次及审计号恢复。 */
    Map<String,Object> lastLease() throws Exception {
        var id=UUID.randomUUID();
        var key=test.batches.key(id);
        test.batches.submitStatusBatch(id,List.of(new CatalogStatusBatchService.StatusTarget(4,1,"paused")),
            "operator","领取退出");
        test.batches.advance(key);
        for(int i=0;i<2;i++) {
            await(() -> {
                var row=test.commands.claim(key);
                return row!=null && test.commands.failed(row,Failure.RESULT_UNKNOWN);
            },8);
        }
        var first=test.app.start("http-b",false,false,false,true,Map.of("CATALOG_FIXTURE_BATCH_LAST_CLAIM",id.toString()));
        var old=test.commands.find(key);
        first.process().destroyForcibly();
        if (!first.process().waitFor(10,TimeUnit.SECONDS)) throw new IllegalStateException("领取进程未退出");
        try(var worker=new CatalogWorker(test.fixture.local,test.service,test.steps,null,SOURCE)) {
            worker.start();
            await(() -> test.batches.query(id).counts().paused()==1,60);
            var paused=snapshot(id);
            var audit=UUID.randomUUID();
            test.batches.retryTarget(audit,id,4,1,"operator","停机后复查原号");
            await(() -> test.commands.find(key).completed(),50);
            return Map.of("id",id,"attempts",old.attempts(),"exit",first.process().exitValue(),
                "fence",old.fence(),"audit",audit,"paused",paused,"done",snapshot(id),
                "stale",test.commands.failed(old,Failure.RESULT_UNKNOWN));
        }
    }

    /** 在真实 HTTP 调用返回后断开回环代理，不交付确认；先查命令再按原号重放。 */
    Map<String,Object> lostDelete() throws Exception {
        var id=UUID.randomUUID();
        var path="/api/advertiser/ad/303";
        var proxy=HttpServer.create(new InetSocketAddress("127.0.0.1",0),1);
        var result=new CompletableFuture<Integer>();
        proxy.createContext("/lose",x -> {
            try (x) {
                result.complete(test.app.call(server,"DELETE",path,null,"owner","ADVERTISER",id,3).statusCode());
            } catch(Exception error) {result.completeExceptionally(error);}
        });
        proxy.start();
        String failure=null;
        try {
            var uri=java.net.URI.create("http://127.0.0.1:"+proxy.getAddress().getPort()+"/lose");
            test.app.http.send(java.net.http.HttpRequest.newBuilder(uri).timeout(java.time.Duration.ofSeconds(16))
                .POST(java.net.http.HttpRequest.BodyPublishers.noBody()).build(),java.net.http.HttpResponse.BodyHandlers.discarding());
        } catch(java.io.IOException lost) {failure=lost.getClass().getSimpleName();}
        finally {proxy.stop(0);}
        var query=get("/3/catalog-commands/"+id,"owner");
        var retry=test.app.call(server,"DELETE",path,null,"owner","ADVERTISER",id,3);
        return Map.of("id",id,"upstream",result.get(5,TimeUnit.SECONDS),"failure",Objects.toString(failure,""),
            "query",query,"retry",retry.statusCode());
    }

    void fanout() throws Exception {
        var lease=lastLease();
        start(true);
        var id=new UUID(UUID.randomUUID().getMostSignificantBits(),0);
        var key=test.batches.key(id);
        var targets=List.of(new CatalogStatusBatchService.StatusTarget(2,1,"active"),
                            new CatalogStatusBatchService.StatusTarget(3,1,"paused"));
        var actor="batch-test";
        var intent="跨分片恢复";
        var submissions=new ArrayList<String>();
        try (var pool=Executors.newFixedThreadPool(2)) {
            var gate=new CyclicBarrier(2);
            Callable<String> same=() -> {
                gate.await(10,TimeUnit.SECONDS);
                return test.batches.submitStatusBatch(id,targets,actor,intent).requestSha256();
            };
            for (var result:pool.invokeAll(List.of(same,same),20,TimeUnit.SECONDS)) submissions.add(result.get());
        }
        String conflict="ACCEPTED";
        try {test.batches.submitStatusBatch(id,targets.subList(0,1),actor,intent);}
        catch (CatalogException rejected) {conflict=rejected.failure().name();}
        emit("ready","shards",shards(),"lease",lease,"batch",snapshot(id),"requests",submissions,"conflict",conflict,
             "container",ONE.getContainerId());

        var docker=ONE.getDockerClient();
        var cid=ONE.getContainerId();
        var healthy=test.batches.targets(id,-1).getFirst().childCommandId();
        var pending=test.batches.targets(id,-1).getLast().childCommandId();
        docker.stopContainerCmd(cid).withTimeout(1).exec();
        try {
            var running=docker.inspectContainerCmd(cid).exec().getState().getRunning();
            emit("fault","fault","SHARD_OFFLINE","effective",!running,"container",cid,"running",running);
            try(var worker=new CatalogWorker(test.fixture.local,test.service,test.steps,null,SOURCE)) {
                worker.start();
                await(() -> {
                    var counts=test.batches.query(id).counts();
                    return counts.completed()==1 && counts.paused()==1;
                },100);
                var read=get("/search?limit=10","owner");
                emit("observed","batch",snapshot(id),"child",child(zero,healthy),"page",read);
            }
        } finally {docker.startContainerCmd(cid).exec();}
        await(() -> {
            try {return one.queryForObject("SELECT 1",Integer.class)==1;}
            catch (RuntimeException unavailable) {return false;}
        },45);
        emit("disabled","effective",!docker.inspectContainerCmd(cid).exec().getState().getRunning(),
            "container",cid,"shards",shards(),"before",snapshot(id),"pending",child(one,pending));
        var audit=UUID.randomUUID();
        test.batches.retryTarget(audit,id,3,1,actor,"故障片恢复后原号补齐");
        try(var worker=new CatalogWorker(test.fixture.local,test.service,test.steps,null,SOURCE)) {
            worker.start();
            await(() -> test.commands.find(key).completed(),60);
        }

        // 在收到真实 Kafka 确认之后丢弃首次确认，保持原始负载，用新租约重投。
        try(var publisher=new CatalogKafkaPublisher(KAFKA.bootstrap(),kafkaIdentity.clusterId(),kafkaIdentity.topicId())) {
            var outbox=test.fixture.outbox;
            var relay=new CatalogRelay(outbox,publisher,SOURCE);
            var old=outbox.claim(1,SOURCE).getFirst();
            var ack=publisher.send(old);
            if (!outbox.failed(old,Failure.RESULT_UNKNOWN)) throw new IllegalStateException();
            await(() -> relay.advance(1)==1,12);
            boolean stale=outbox.published(old,ack.partition(),ack.offset());
            var latest=outbox.find(1,old.eventId());
            relay.advance(0);
            drain();
            var original=outbox.find(1,CatalogEventCodec.eventId(SOURCE,303,1));
            var deleted=lostDelete();
            relay.advance(1);
            drain();
            var late=publisher.send(original);
            drain();
            var query=get("/search?limit=10","owner");
            var copies=new CatalogPhysicalTransactionTest().consume(old.eventId(),2).stream()
                .map(r -> Map.of("digest",sha256(r.value()),"offset",r.offset())).toList();
            emit("recovered","healthy",query.path("code").asInt()==200,"page",query,"batch",snapshot(id),
                 "audit",audit,"child",child(zero,healthy),"resumed",child(one,pending),
                 "oldFence",old.fence(),"newFence",latest.fence(),"stale",stale,"copies",copies,
                 "delete",deleted,"late",late.offset(),"position",store.positions(),"diff",diff(),
                 "quarantine",store.quarantinedCount());
        }
    }
}
