package com.recsys.recengine.filter.seen;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.behavior.events.*;
import com.recsys.common.constant.*;
import com.recsys.common.dto.*;
import com.recsys.common.query.QueryUnderstandingService;
import com.recsys.common.rank.RankedItem;
import com.recsys.common.recall.*;
import com.recsys.persistence.spring.SpringSqlSessions;
import com.recsys.platform.web.PublicHttpException;
import com.recsys.rank.*;
import com.recsys.recengine.*;
import com.recsys.recengine.coldstart.ColdStartDetector;
import com.recsys.recengine.content.ContentGateway;
import com.recsys.recengine.experiment.*;
import com.recsys.recengine.filter.*;
import com.recsys.recengine.persistence.mapper.primary.EngineBehaviorMapper;
import com.recsys.recengine.rerank.*;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.testcontainers.containers.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.LongStream;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.*;
import static com.recsys.recengine.filter.seen.SeenRecoveryFixture.await;

/** 07 隔离数据库、真实 relay 与两个独立引擎 JVM。固定召回与排序，反馈与缓存走正式组件。 */
public class Batch2FeedbackHost extends VersionedSeenKafkaRedisTest {
    static final ObjectMapper JSON=new ObjectMapper();
    static final String OWNER=System.getProperty("recsys.owner");
    static Path root;
    static final SeenStream LIVE=SeenStream.LIVE;
    static final String INIT="CREATE TABLE user_behavior(id BIGSERIAL PRIMARY KEY,user_id BIGINT,item_id BIGINT,action TEXT,"
            +"value DOUBLE PRECISION,scene TEXT,bucket TEXT,ts TIMESTAMP DEFAULT now(),position INT,exposure_id TEXT);"
            +"CREATE UNIQUE INDEX uq_behavior_click_exposure ON user_behavior(exposure_id) WHERE action='CLICK' AND exposure_id IS NOT NULL;"
            +"COMMENT ON TABLE user_behavior IS '反馈原号对照行为';";

    /** 独占服务复用同一个 JDBC 来源配置，口令仅由子进程环境继承。 */
    static DriverManagerDataSource dataSource() {
        int port=Integer.parseInt(System.getenv("RX_PORT"));
        if(port<=1024 || port>65535 || port==5432)throw new IllegalArgumentException("未绑定反馈库私有端口");
        String database=Objects.requireNonNull(System.getenv("RX_DATABASE"));
        if(!database.matches("[A-Za-z0-9_]+"))throw new IllegalArgumentException("反馈库名无效");
        return new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:"+port+"/"+database+"?socketTimeout=1&connectTimeout=1",
                System.getenv("RX_USER"),System.getenv("RX_PASSWORD"));
    }

    static void worker(String[] args) throws Exception {
        var factory=SeenRecoveryFixture.redisFactory(args[1],Integer.parseInt(args[2]));
        try {
            var redis=new StringRedisTemplate(factory);
            SeenItemsSource source;
            if(args[0].equals("db")) {
                var sessions=new SqlSessionTemplate(SpringSqlSessions.create(dataSource(),
                        "classpath*:mapper/recengine/primary/EngineBehaviorMapper.xml"));
                source=new DbSeenItemsSource(sessions.getMapper(EngineBehaviorMapper.class));
            } else source=new ReplicaSeenItemsSource(redis);
            var props=new RecEngineProperties();
            boolean strict=args[3].equals("strict");
            props.getCache().setFeedbackGenerations(strict);
            props.getCache().setCandidateChecks(args[3].equals("candidate"));
            props.getCache().setResultEnabled(!args[3].equals("disabled"));
            props.getCache().setStrictFreshness(strict);
            props.getCache().setCoalesceWaitMs(2000);
            props.getCache().setActiveTtlSeconds(3);
            props.getCache().setRecTtlSeconds(3);
            var meters=new SimpleMeterRegistry();
            var calls=new AtomicInteger();
            var hits=new AtomicInteger();
            var writes=new AtomicInteger();
            var unknown=meters.counter("recsys.recommend.result.cache.events","reason","feedback_unknown");
            var keyName=new java.util.concurrent.atomic.AtomicReference<String>();
            var cache=new RecCache(redis,JSON,props,meters) {
                @Override public void put(Scope key,List<RecommendItem> items,String bucket,long changed){
                    writes.incrementAndGet();
                    super.put(key,items,bucket,changed);
                }
                @Override public CacheEntry get(Scope key) {
                    keyName.set(key.feedback()==null?RedisKeys.recommendResult(key.userId(),key.scene(),key.size(),key.version()):
                            RedisKeys.recommendSnapshot(key.userId(),key.scene(),key.size(),key.version(),key.feedback()));
                    var result=super.get(key);
                    if(result!=null)hits.incrementAndGet();
                    return result;
                }
            };
            var recall=mock(RecallService.class);
            when(recall.recall(any())).thenAnswer(call->{
                calls.incrementAndGet();
                return LongStream.rangeClosed(1,4).mapToObj(i->new RecallItem(i,1,RecallChannel.HOT)).toList();
            });
            var pre=mock(PreRankService.class);
            when(pre.preRank(anyLong(),anyList(),anyMap(),eq("feed"))).thenAnswer(c->c.getArgument(1));
            var rank=mock(RankRouter.class);
            when(rank.rank(anyLong(),anyList(),eq("feed"),nullable(String.class))).thenAnswer(c->
                    c.<List<Long>>getArgument(1).stream().map(i->new RankedItem(i,.5,Map.of())).toList());
            var rerank=mock(RerankRouter.class);
            when(rerank.rerank(anyString(),anyList(),any())).thenAnswer(c->c.<List<RerankCandidate>>getArgument(1)
                    .stream().map(RerankCandidate::itemId).sorted().limit(3).map(i->new RecommendItem(i,.5,List.of("HOT"),"test")).toList());
            var experiments=mock(ExperimentService.class);
            when(experiments.assign(anyLong(),eq("feed"))).thenAnswer(c->new ExperimentDecision());
            var engine=new RecommendOrchestrator(recall,rank,pre,mock(ShadowRankRunner.class),mock(ContentGateway.class),
                    cache,props,experiments,rerank,mock(ExposureLogger.class),mock(ColdStartDetector.class),new SeenItemsFilter(source),
                    mock(QueryUnderstandingService.class),mock(PersonalizationScorer.class),mock(RecScoreCalibrator.class),
                    mock(FtrlScorer.class),mock(BanditScorer.class),mock(DynamicTuningService.class),mock(TraceIds.class),meters);
            var select=Arrays.stream(RecommendOrchestrator.class.getDeclaredMethods())
                    .filter(m->m.getName().equals("selectInputs")).findFirst().orElseThrow();
            select.setAccessible(true);
            select.invoke(engine,"","legacy",strict?OWNER:"","test",Optional.empty(),Optional.empty(),null);
            var input=new java.io.BufferedReader(new java.io.InputStreamReader(System.in,java.nio.charset.StandardCharsets.UTF_8));
            for(String line;(line=input.readLine())!=null;) {
                boolean compat=line.startsWith("compat:");
                long id=Long.parseLong(compat?line.substring(7):line);
                props.getCache().setStrictFreshness(strict && !compat);
                int writesBefore=writes.get();
                double unknownBefore=unknown.count();
                var row=new TreeMap<String,Object>();
                row.put("pid",ProcessHandle.current().pid());
                row.put("user",id);
                row.put("generation",source.generation(id).map(SeenGeneration::generation).orElse(-1L));
                try {
                    var page=engine.recommend(new RecommendRequest(id,3,"feed"));
                    row.put("items",page.items().stream().map(RecommendItem::itemId).toList());
                    row.put("exposures",page.items().stream().map(RecommendItem::exposureId).toList());
                    row.put("status",200);
                } catch(PublicHttpException rejected) {row.put("status",rejected.getStatusCode().value());}
                row.put("cache",keyName.get());
                row.put("unknown",unknown.count()-unknownBefore);
                row.put("writes",writes.get()-writesBefore);
                row.put("calls",calls.get());
                row.put("hits",hits.get());
                System.out.println("RX07 "+JSON.writeValueAsString(row));
            }
        } finally {factory.destroy();}
    }

    static final class Engine implements AutoCloseable {
        final Process child;
        Engine(String name, String source) throws Exception {this(name,source,"strict");}
        Engine(String name,String source,String profile) throws Exception {
            var builder=new ProcessBuilder("java","-Xmx384m","-XX:ActiveProcessorCount=2","-Drecsys.owner="+OWNER,
                    "-cp", System.getProperty("java.class.path"),Batch2FeedbackHost.class.getName(),
                    source,REDIS.getHost(),""+REDIS.getMappedPort(6379),profile);
            builder.environment().clear();
            if(source.equals("db"))builder.environment().putAll(Map.of("RX_PORT",PG.getMappedPort(5432).toString(),
                    "RX_DATABASE",PG.getDatabaseName(),"RX_USER",PG.getUsername(),
                    "RX_PASSWORD", PG.getPassword()));
            child=builder.redirectError(root.resolve(source+name+".log").toFile()).start();
        }
        com.fasterxml.jackson.databind.JsonNode read(long user) throws Exception {return read(""+user);}
        com.fasterxml.jackson.databind.JsonNode read(String user) throws Exception {
            child.outputWriter().write(user+"\n");
            child.outputWriter().flush();
            String line;
            do {line=Objects.requireNonNull(child.inputReader().readLine());}while(!line.startsWith("RX07 "));
            return JSON.readTree(line.substring(5));
        }
        public void close() throws Exception {
            child.getOutputStream().close();
            if(!child.waitFor(5,TimeUnit.SECONDS))child.destroyForcibly().waitFor();
        }
    }

    static BehaviorEventRepository prepare(DriverManagerDataSource ds) throws Exception {
        var jdbc=new JdbcTemplate(ds);
        jdbc.execute(INIT);
        for(var name:List.of("id","user_id","item_id","action","value","scene","bucket","ts","position","exposure_id"))
            jdbc.execute("COMMENT ON COLUMN user_behavior."+name+" IS '合成行为字段 "+name+"'");
        try(var c=ds.getConnection();var sql=c.createStatement()) {
            sql.execute("SET recsys.migration_sha256='"+BehaviorEventRepository.migrationSha256()+"'");
            sql.execute(Files.readString(Path.of("recsys-behavior/src/main/resources",BehaviorEventRepository.MIGRATION)));
            sql.execute(Files.readString(Path.of("recsys-behavior/src/main/resources/db/feedback/V001__seen_generation.sql")));
        }
        var sessions=new SqlSessionTemplate(SpringSqlSessions.create(ds,"classpath*:mapper/behavior/primary/**/*.xml"));
        var repo=new BehaviorEventRepository(sessions,new DataSourceTransactionManager(ds));
        repo.verifySchema();
        return repo;
    }

    /** 每次写入通过行为仓储接受。副本只有在实际消费后才允许核对后继交付。 */
    void apply(BehaviorEventRepository repo,BehaviorEventRelay relay,boolean replica,BehaviorEvent event) throws Exception {
        assertEquals(BehaviorEventRepository.Acceptance.INSERTED,repo.accept(event));
        if(!replica)return;
        assertTrue(relay.relayOne());
        var ref=event.exposureId();
        var db=new JdbcTemplate(new DriverManagerDataSource(PG.getJdbcUrl(),PG.getUsername(),PG.getPassword()));
        var id=db.queryForObject("SELECT event_id FROM behavior_event_outbox JOIN user_behavior ON behavior_id=user_behavior.id "+
                "WHERE exposure_id=?",String.class,ref);
        var query="SELECT partition_id,record_offset,status FROM seen_record WHERE convert_from(value_bytes,'UTF8')::json->>'eventId'=?";
        await(()->!f.jdbc.queryForList(query,id).isEmpty(),15);
        var row=f.jdbc.queryForMap(query,id);
        waitOffset(LIVE,((Number)row.get("partition_id")).intValue(),((Number)row.get("record_offset")).longValue()+1);
        assertEquals(event.action()==ActionType.IMPRESSION?"NO_EFFECT":"APPLIED",f.jdbc.queryForMap(query,id).get("status"));
    }

    /** 只观察实际 PTTL。远离窗口时减少轮询，临界区留出调度余量，禁止改写过期时间。 */
    static long awaitTtl(StringRedisTemplate redis,String key,long remaining,long target) throws InterruptedException {
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(6);
        while(remaining>target){
            assertNotEquals(-1L,remaining,"缓存键没有到期时间");
            assertTrue(System.nanoTime()<deadline,"等待 TTL 超时");
            Thread.sleep(Math.min(250,Math.max(1,remaining-target-40)));
            remaining=redis.getExpire(key,TimeUnit.MILLISECONDS);
        }
        return remaining;
    }

    /** 每个边界用独立用户。以实际剩余时间唤醒，不能从配置反推键尚未过期。 */
    List<Object> matrix(String source,BehaviorEventRepository repo,BehaviorEventRelay relay,
                        StringRedisTemplate redis,Engine strictA,Engine strictB) throws Exception {
        boolean replica=source.equals("replica");
        var rows=new ArrayList<>();
        long user=830000;
        for(var profile:List.of("strict","candidate","disabled")){
            boolean strict=profile.equals("strict"),disabled=profile.equals("disabled");
            try(var left=strict?null:new Engine(profile+"a",source,profile);
                var right=strict?null:new Engine(profile+"b",source,profile)){
                var a=strict?strictA:left;
                var b=strict?strictB:right;
                for(var phase:disabled?List.of("bypass"):List.of("hit","middle","edge","expired")){
                    for(var action:List.of("click","duplicate","impression","all")){
                        ++user;
                        if(replica)SeenRedis.add(redis,user,21L);
                        var record=new TreeMap<String,Object>();
                        record.put("profile",profile);
                        record.put("phase",phase);
                        record.put("action",action);
                        BehaviorEvent previous=null;
                        if(action.equals("duplicate")){
                            var old=a.read(user);
                            record.put("old",old);
                            previous=new BehaviorEvent(user,1L,ActionType.CLICK,1,"feed",null,System.currentTimeMillis(),
                                    old.path("exposures").get(0).asText());
                            apply(repo,relay,replica,previous);
                        }
                        // 反馈前才允许重采。保留越窗原页，等键自然过期后同用户重读，不重发预置点击。
                        var missed=new ArrayList<Map<String,Object>>();
                        record.put("missed",missed);
                        com.fasterxml.jackson.databind.JsonNode first;
                        while(true){
                            first=a.read(user);
                            var second=a.read(user);
                            var key=second.path("cache").asText();
                            long ttl=disabled?-2:redis.getExpire(key,TimeUnit.MILLISECONDS);
                            assertTrue(disabled || ttl>0,"二读后无有效缓存");
                            long target=switch(phase){
                                case "middle" -> ttl/2;
                                case "edge" -> 90;
                                case "expired" -> -2;
                                default -> ttl;
                            };
                            long remaining=awaitTtl(redis,key,ttl,target);
                            assertNotEquals(-1L,remaining,"缓存键没有到期时间");
                            var sample=new TreeMap<String,Object>();
                            sample.put("first",first);
                            sample.put("second",second);
                            sample.put("ttl",ttl);
                            sample.put("remaining",remaining);
                            boolean skipped=switch(phase){
                                case "edge" -> remaining<=0;
                                case "middle" -> remaining==-2 || ttl/2.0-remaining>=120;
                                default -> false;
                            };
                            if(!skipped){
                                record.putAll(sample);
                                break;
                            }
                            if(missed.size()==2){
                                record.putAll(sample);
                                JSON.writeValue(root.resolve("missed-window.json").toFile(),record);
                                throw new AssertionError("三次均越过采样窗口，未提交反馈");
                            }
                            sample.put("expired",awaitTtl(redis,key,remaining,-2));
                            missed.add(sample);
                        }
                        if(previous!=null)record.put("retry",repo.accept(previous).name());
                        else {
                            var kind=action.equals("all")?ActionType.LIKE:action.equals("click")?ActionType.CLICK:ActionType.IMPRESSION;
                            for(long item=1;item<=(action.equals("all")?4:1);item++)
                                apply(repo,relay,replica,new BehaviorEvent(user,item,kind,1,"feed",null,System.currentTimeMillis(),
                                        kind==ActionType.LIKE?UUID.randomUUID().toString():first.path("exposures").get(0).asText()));
                        }
                        record.put("later",b.read(user));
                        record.put("again",a.read(user));
                        rows.add(record);
                    }
                }
            }
        }
        return rows;
    }

    /** 验证丢集合、丢元数据和实际暂停时的原坐标重投。恢复由受控 RESTORE 命令负责。 */
    Map<String,Object> recoverReplica(SeenRecoveryFixture.Runtime live,Engine a,Engine b,long user,int p,long offset)
            throws Exception {
        var result=new TreeMap<String,Object>();
        var seen=RedisKeys.seenItems(user);
        var meta=RedisKeys.seenGeneration(user);
        var original=f.at(LIVE,p,offset);
        live.listener.stop();
        long before=committed(LIVE,p);
        publish(LIVE,p,user,original.valueBytes());
        assertEquals(before,committed(LIVE,p));
        assertNull(f.at(LIVE,p,before));
        assertTrue(live.redis.delete(seen));
        result.put("missingSet",List.of(a.read(user),b.read(user)));
        assertTrue(live.redis.delete(meta));
        SeenRedis.add(live.redis,user,21L);
        var id=UUID.randomUUID();
        live.recovery.requestRecovery(id,original.recordId(),SeenRecoveryService.Mode.RESTORE,original.digest(),
                "owner","丢失集合后按原号恢复");
        assertEquals("SUCCEEDED",live.recovery.advance(id).status());
        assertEquals(Set.of("1","21"),live.redis.opsForSet().members(seen));
        assertTrue(live.redis.delete(meta));
        result.put("missingMetadata",List.of(a.read(user),b.read(user)));
        live.listener.start();
        waitOffset(LIVE,p,before+1);
        var repeated=f.at(LIVE,p,before);
        assertArrayEquals(original.valueBytes(),repeated.valueBytes());
        assertEquals("APPLIED",repeated.status());
        result.put("positions",List.of(before,committed(LIVE,p)));
        result.put("members",new TreeSet<>(live.redis.opsForSet().members(seen)));
        result.put("generation",SeenRedis.generation(live.redis,user).orElseThrow().generation());
        return result;
    }

    /** 在同一个独占副本另取测试用户，运行合并请求及有界等待组件的全部断言。 */
    static List<String> pressure(StringRedisTemplate redis) throws Exception {
        var ran=new ArrayList<String>();
        var method=Class.forName("com.recsys.recengine.FeedbackCacheProbe").getDeclaredMethod("run",StringRedisTemplate.class);
        method.setAccessible(true);
        method.invoke(null,redis);
        ran.add(method.getDeclaringClass().getSimpleName()+"."+method.getName());
        var type=Class.forName("com.recsys.recengine.CandidateFlightsTest");
        var ctor=type.getDeclaredConstructor();
        ctor.setAccessible(true);
        for(var name:List.of("boundsWaitersAndDoesNotShareDeliveryIds","leaderFailureReleasesAllSlots","invalidationStormLeavesRoomForColdUsers")){
            var test=type.getDeclaredMethod(name);
            test.setAccessible(true);
            test.invoke(ctor.newInstance());
            ran.add(name);
        }
        return ran;
    }

    /** 独立线程记录可见区间。下界用前次未命中的请求开始时刻，避免缩小轮询误差。 */
    static List<Long> observe(java.util.function.BooleanSupplier ready,long start,long deadline) throws Exception {
        long lower=start,polls=0;
        while(System.nanoTime()<deadline){
            long attempt=System.nanoTime();
            polls++;
            boolean present=ready.getAsBoolean();
            long end=System.nanoTime();
            if(present && end<=deadline)return List.of(lower,end,polls);
            if(present)break;
            lower=attempt;
            Thread.sleep(1);
        }
        return List.of(lower,-1L,polls);
    }

    /** 每源独占进程与库。投影流只从实际发件读取；单调时钟覆盖受理、可读和下一页。 */
    List<Object> measure(String source,String mode) throws Exception {
        boolean replica=source.equals("replica");
        var ds=new DriverManagerDataSource(PG.getJdbcUrl(),PG.getUsername(),PG.getPassword());
        var repo=prepare(ds);
        var jdbc=new JdbcTemplate(ds);
        var result=new ArrayList<>();
        setup();
        var dest=BehaviorEventRepository.Destination.LIVE;
        try(var live=runtime(LIVE);
            var pool=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
            var publisher=new BehaviorKafkaPublisher(new KafkaProducer<>(Map.of("bootstrap.servers",KAFKA.bootstrap(),
                    "key.serializer",StringSerializer.class,"value.serializer",StringSerializer.class,"acks","all")),
                    dest,topics.get(LIVE));
            var a=new Engine("a",source);var b=new Engine("b",source)) {
            var relay=new BehaviorEventRelay(repo,publisher,new BehaviorEventCodec(),new SimpleMeterRegistry(),dest);
            if(replica) {
                live.projection.enableGenerations(true);
                live.initialize();
                live.listener.start();
            }
            int rounds=mode.equals("delay") ? 101 : 2;
            for(int n=0;n<rounds;n++) {
                long user=810000+n;
                if(replica)SeenRedis.add(live.redis,user,21L);
                var record=new TreeMap<String,Object>();
                var first=a.read(user);
                var second=a.read(user);
                record.put("first",first);
                record.put("second",second);
                var page=n%2==0 ? a:b;
                String ref=first.get("exposures").get(0).asText();
                var event=new BehaviorEvent(user,1L,ActionType.CLICK,1,"feed",null,System.currentTimeMillis(),ref);
                long t0=System.nanoTime();
                long deadline=t0+TimeUnit.SECONDS.toNanos(10);
                var commit=pool.submit(()->observe(()->jdbc.queryForObject(
                        "SELECT count(*) FROM feedback_v1.member WHERE user_id=? AND item_id=1",Integer.class,user)==1,
                        t0,deadline));
                var projection=replica?pool.submit(()->observe(()->live.redis.opsForSet().isMember("seen:"+user,"1"),
                        t0,deadline)):commit;
                record.put("accepted",repo.accept(event).toString());
                long t1=System.nanoTime();
                if(replica)assertTrue(relay.relayOne());
                long publish=System.nanoTime();
                var sample=projection.get(15,TimeUnit.SECONDS);
                long t2=sample.get(1);
                record.put("deadline",deadline);
                record.put("sample",sample);
                if(t2!=-1){
                    record.put("later",page.read(user));
                    record.put("t",List.of(t0,t1,t2,System.nanoTime()));
                }else{
                    assertEquals("delay",mode);
                    record.put("t",Arrays.asList(t0,t1,null,null));
                }
                record.put("commit",commit.get(15,TimeUnit.SECONDS));
                record.put("publish",publish);
                var outbox=jdbc.queryForMap("SELECT event_id,status,wire_payload_sha256,floor(extract(epoch FROM o.created_at)*1000)::bigint AS captured_ms, floor(extract(epoch FROM o.published_at)*1000)::bigint AS published_ms FROM behavior_event_outbox o "
                        +"JOIN user_behavior u ON u.id=o.behavior_id WHERE u.exposure_id=?",ref);
                record.put("outbox",outbox);
                if(t2==-1){result.add(record);continue;}
                if(replica) {
                    var observed=f.jdbc.queryForMap("SELECT partition_id,record_offset,encode(sha256(value_bytes),'hex') AS sha,"
                            +"status FROM seen_record WHERE convert_from(value_bytes,'UTF8')::json->>'eventId'=?",outbox.get("event_id"));
                    record.put("projection",observed);
                    int part=((Number)observed.get("partition_id")).intValue();
                    long next=((Number)observed.get("record_offset")).longValue()+1;
                    waitOffset(LIVE,part,next);
                    record.put("next",committed(LIVE,part));
                }
                record.put("duplicate",repo.accept(event).toString());
                record.put("again",b.read(user));
                if(mode.equals("unknown")) {
                    if(replica) {
                        String key=RedisKeys.seenGeneration(user);
                        String count=(String)live.redis.opsForHash().get(key,"members");
                        live.redis.opsForHash().put(key,"members","999");
                        record.put("bad",List.of(a.read(user),b.read(user)));
                        record.put("compat",a.read("compat:"+user));
                        live.redis.opsForHash().put(key,"members",count);
                        if(n==rounds-1){
                            var observed=(Map<?,?>)record.get("projection");
                            record.put("loss",recoverReplica(live,a,b,user,((Number)observed.get("partition_id")).intValue(),
                                    ((Number)observed.get("record_offset")).longValue()));
                            record.put("pressure",pressure(live.redis));
                        }
                    } else {
                        PG.getDockerClient().pauseContainerCmd(PG.getContainerId()).exec();
                        try {
                            record.put("bad",List.of(a.read(user),b.read(user)));
                            record.put("compat",a.read("compat:"+user));
                        }
                        finally {PG.getDockerClient().unpauseContainerCmd(PG.getContainerId()).exec();}
                    }
                    record.put("recovered",List.of(a.read(user),b.read(user)));
                }
                if(mode.equals("fresh-page") && n==rounds-1)record.put("matrix",matrix(source,repo,relay,live.redis,a,b));
                result.add(record);
            }
        }
        return result;
    }

    final Map<String,Object> unacked=new TreeMap<>(Map.of("name","before_offset"));
    final Map<String,Object> lost=new TreeMap<>(Map.of("name","redis_loss"));
    final long[] starts=new long[2];

    static Map<String,Object> point(String key,Object value){
        return Map.of("atMs",System.currentTimeMillis(),key,value);
    }

    /** 切换数据库时不复用 JDBC 会话。仅保留专属消息、组及 Redis 实例。 */
    Map<String,Object> recover(com.fasterxml.jackson.databind.JsonNode request) throws Exception {
        var pg=request.path("pg");
        int port=pg.path("PGPORT").asInt();
        if(!"127.0.0.1".equals(pg.path("PGHOST").asText()) || port<=1024 || port>65535 || port==5432 ||
                !"seen".equals(pg.path("PGDATABASE").asText()) || !"writer_seen".equals(pg.path("PGUSER").asText())
                || pg.path("PGPASSWORD").asText("").isEmpty())throw new IllegalArgumentException("恢复库未绑定本域私有地址");
        f=new SeenRecoveryFixture(new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:"+
                port+"/seen",pg.path("PGUSER").asText(),pg.path("PGPASSWORD").asText()));
        var stage=request.path("stage").asText();
        var result=new TreeMap<String,Object>();
        if(stage.equals("seed")){
            f.migrate();
            var topic=com.recsys.common.behavior.LegacyBehaviorAccepted.LIVE_TOPIC+".c2-"+UUID.randomUUID();
            topics.put(LIVE,topic);
            groups.put(LIVE,SeenRecoveryFixture.group());
            SeenRecoveryFixture.topic(KAFKA.bootstrap(),topic,2);
        }
        f.repo.verifySchema();
        long user=817013;
        String key=RedisKeys.seenItems(user);
        try(var live=runtime(LIVE);var client=SeenRecoveryFixture.admin(KAFKA.bootstrap())){
            live.projection.enableGenerations(true);
            var topic=topics.get(LIVE);
            var cluster=client.describeCluster().clusterId().get(10,TimeUnit.SECONDS);
            var identity=client.describeTopics(List.of(topic)).allTopicNames().get(10,TimeUnit.SECONDS).get(topic).topicId().toString();
            result.put("config",List.of(cluster,identity,topic,groups.get(LIVE),LIVE.name()));
            result.put("migration",SeenRecoveryRepository.migrationSha256());
            if(stage.equals("seed")){
                System.err.printf("RX13 %d %s %s %s %s %s%n",ProcessHandle.current().pid(),OWNER,KAFKA.getContainerId(),
                        KAFKA.bootstrap(),REDIS.getContainerId(),REDIS.getHost()+":"+REDIS.getMappedPort(6379));
                live.initialize();
                live.listener.start();
                publish(LIVE,0,user,wire(LIVE,user,1,ActionType.CLICK));
                waitOffset(LIVE,0,1);
                live.listener.stop();
            }else if(stage.equals("delta")){
                byte[] value=wire(LIVE,user,2,ActionType.CLICK,"2");
                publish(LIVE,0,user,value);
                unacked.put("trigger",point("next",committed(LIVE,0)));
                // 在正式投影已提交后停住，监听器尚未提交 Kafka 的下一位点。
                assertEquals(SeenProjectionService.Outcome.ACK,live.projection.consume(LIVE.name(),0,1,
                        Long.toString(user).getBytes(java.nio.charset.StandardCharsets.UTF_8),value));
                var record=f.at(LIVE,0,1);
                result.put("commits",List.of(point("commitId",record.recordId())));
                assertEquals("APPLIED",record.status());
                assertEquals(1,committed(LIVE,0));
                unacked.put("observed",point("record",List.of(record.status(),record.digest(),committed(LIVE,0))));
                lost.put("trigger",point("members",live.redis.opsForSet().members(key)));
                assertEquals(2,SeenRedis.generation(live.redis,user).orElseThrow().generation());
                assertEquals(2L,live.redis.delete(List.of(key,RedisKeys.seenGeneration(user))));
                assertFalse(live.redis.hasKey(key));
                lost.put("observed",point("size",live.redis.opsForSet().size(key)));
            }else if(stage.equals("replay") && request.path("site").asText().equals("new")){
                for(int p=0;p<2;p++)starts[p]=committed(LIVE,p);
                assertNull(f.at(LIVE,0,1));
                var record=f.at(LIVE,0,0);
                var id=UUID.randomUUID();
                lost.put("disabled",point("restore",id));
                live.recovery.requestRecovery(id,record.recordId(),SeenRecoveryService.Mode.RESTORE,record.digest(),"owner","恢复切点投影");
                assertEquals("SUCCEEDED",live.recovery.advance(id).status());
                assertEquals(Set.of("1"),live.redis.opsForSet().members(key));
                lost.put("recovered",point("members",live.redis.opsForSet().members(key)));
                live.listener.start();
                unacked.put("disabled",point("listener",live.listener.isRunning()));
                waitOffset(LIVE,0,2);
                live.listener.stop();
                assertEquals("APPLIED",f.at(LIVE,0,1).status());
                unacked.put("recovered",point("projection",List.of(f.at(LIVE,0,1).digest(),committed(LIVE,0))));
            }
            result.put("tombstones",f.jdbc.queryForList("SELECT digest FROM seen_record WHERE value_bytes IS NULL ORDER BY digest"));
            result.put("fields",Map.of("members",new TreeSet<>(live.redis.opsForSet().members(key)),
                    "generation",SeenRedis.generation(live.redis,user).map(SeenGeneration::generation).orElse(-1L),
                    "applied",f.repo.statusCount(LIVE.name(),"APPLIED")));
            result.put("faults",List.of(lost,unacked));
            var offsets=new ArrayList<>();
            for(int p=0;p<2;p++){
                var row=new TreeMap<String,Object>(Map.of("topic",identity,"cluster",cluster,"group",groups.get(LIVE),"partition",""+p));
                var part=new org.apache.kafka.common.TopicPartition(topic,p);
                if(stage.equals("read")){
                    row.put("earliest",client.listOffsets(Map.of(part,org.apache.kafka.clients.admin.OffsetSpec.earliest())).partitionResult(part).get().offset());
                    row.put("end",client.listOffsets(Map.of(part,org.apache.kafka.clients.admin.OffsetSpec.latest())).partitionResult(part).get().offset());
                    row.put("start",starts[p]);
                    row.put("appliedNext",committed(LIVE,p));
                }else row.put("next",committed(LIVE,p));
                offsets.add(row);
            }
            result.put("offsets",offsets);
            return result;
        }
    }

    /** 真实提交和回滚都从权威表复读；两条引用中只撤最后一条才推进反馈代。 */
    static List<Map<String,Object>> revisions(DriverManagerDataSource ds) throws Exception {
        var repo=prepare(ds);
        var db=new JdbcTemplate(ds);
        var rows=new ArrayList<Map<String,Object>>();
        Runnable read=()->rows.add(db.queryForMap("""
                SELECT COALESCE((SELECT generation FROM feedback_v1.revision WHERE user_id=910007),0) AS generation,
                       COALESCE((SELECT refs FROM feedback_v1.member WHERE user_id=910007 AND item_id=1),0) AS refs,
                       (SELECT count(*) FROM user_behavior WHERE user_id=910007 AND item_id=1) AS facts,
                       (SELECT count(*) FROM behavior_event_outbox) AS outbox
                """));
        // 仓储脱敏后不透传 PG 异常。只有实际进入发件约束才调用 nextval，序列不随事务回滚。
        db.execute("CREATE SEQUENCE reject_probe");
        db.execute("ALTER TABLE behavior_event_outbox ADD CONSTRAINT reject_event CHECK(nextval('reject_probe')=0) NOT VALID");
        var click=new BehaviorEvent(910007L,1L,ActionType.CLICK,1,"feed",null,System.currentTimeMillis(),UUID.randomUUID().toString());
        try {
            var failure=assertThrowsExactly(IllegalStateException.class,()->repo.accept(click));
            assertEquals("行为持久化操作失败，结果可能未知",failure.getMessage());
            assertNull(failure.getCause());
            // 仓储事务已结束，DriverManagerDataSource 在独立连接重新读库。
            read.run();
            var rejected=db.queryForObject("SELECT CASE WHEN is_called THEN last_value ELSE 0 END FROM reject_probe",Long.class);
            assertEquals(1L,rejected);
            rows.getFirst().put("rejected",rejected);
            assertEquals(0L,rows.getFirst().get("outbox"));
            assertEquals(0L,rows.getFirst().get("facts"));
        } finally {
            db.execute("ALTER TABLE behavior_event_outbox DROP CONSTRAINT reject_event");
            db.execute("DROP SEQUENCE reject_probe");
        }
        try(var pool=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()){
            var go=new java.util.concurrent.CountDownLatch(1);
            var jobs=List.of(1,2).stream().map(k->pool.submit(()->{go.await();return repo.accept(click);})).toList();
            go.countDown();
            assertEquals(Set.of(BehaviorEventRepository.Acceptance.INSERTED,BehaviorEventRepository.Acceptance.DUPLICATE),
                    Set.of(jobs.getFirst().get(20,TimeUnit.SECONDS),jobs.getLast().get(20,TimeUnit.SECONDS)));
        }
        read.run();
        db.update("INSERT INTO user_behavior(user_id,item_id,action) VALUES(910007,1,'LIKE')");
        read.run();
        assertEquals(1,db.update("DELETE FROM user_behavior WHERE user_id=910007 AND action='LIKE'"));
        read.run();
        assertEquals(1,db.update("DELETE FROM user_behavior WHERE user_id=910007 AND action='CLICK'"));
        read.run();
        return rows;
    }

    /** 复用既有两个工作进程的写入屏障，使用另一个独占副本避免先前用户和键污染。 */
    static Map<String,Object> afterReview() throws Exception {
        var result=new TreeMap<String,Object>();
        var folder=Files.createDirectory(root.resolve("after"));
        try(var redis=new GenericContainer<>("redis:7-alpine").withExposedPorts(6379).withLabel("recsys.owner",OWNER)){
            redis.start();
            var race=CandidateMultiInstanceIT.class.getDeclaredMethod("race",Path.class,GenericContainer.class,
                    CandidateMultiInstanceIT.Projection.class);
            race.setAccessible(true);
            race.invoke(null,folder,redis,null);
            for(String name:List.of("A","B")){
                result.put(name,Files.readAllLines(folder.resolve(name+".ids")));
                result.put(name+"Calls",Integer.parseInt(Files.readString(folder.resolve(name+".calls"))));
            }
            result.put("turns",LongStream.range(0,40).filter(i->Files.exists(folder.resolve("turn"+i))).count());
        }
        return result;
    }

    static void joint() throws Exception {
        try(KAFKA;REDIS){
            for(var c:List.of(KAFKA,REDIS)){c.withLabel("recsys.owner",OWNER);c.start();}
            var host=new Batch2FeedbackHost();
            var input=new java.io.BufferedReader(new java.io.InputStreamReader(System.in));
            for(String line;(line=input.readLine())!=null;)
                System.out.println("RX13 "+JSON.writeValueAsString(host.recover(JSON.readTree(line))));
        }finally{closeClient();}
    }

    public static void main(String[] args) throws Exception {
        if(args[0].equals("recovery")){joint();return;}
        if(args.length==4){worker(args);return;}
        root=Path.of(args[0]);
        var mode=args[1];
        System.setProperty("surefire.test.class.path",System.getProperty("java.class.path"));
        try(KAFKA;PG;REDIS) {
            for(var c:List.of(PG,KAFKA,REDIS)) {c.withLabel("recsys.owner",OWNER);c.start();}
            // 容器内部允许标准端口，宿主只能使用新容器实际映射的回环端口。
            assertTrue(Set.of("127.0.0.1","localhost").contains(PG.getHost()));
            int mapped=PG.getMappedPort(5432);
            assertTrue(mapped>1024 && mapped<=65535 && mapped!=5432);
            assertTrue(PG.getJdbcUrl().startsWith("jdbc:postgresql://"+PG.getHost()+":"+mapped+"/"));
            assertEquals(OWNER,PG.getContainerInfo().getConfig().getLabels().get("recsys.owner"));
            var host=new Batch2FeedbackHost();
            var report=new TreeMap<String,Object>();
            try {
                if(mode.equals("late-fill")) {
                    host.setup();
                    host.liveProjectionInvalidatesBothEngines(root);
                    for(String name:List.of("A","B")) {
                        report.put(name,Files.readAllLines(root.resolve(name+".ids")));
                        report.put(name+"Calls",Integer.parseInt(Files.readString(root.resolve(name+".calls"))));
                    }
                    report.put("attempts",host.f.jdbc.queryForList("SELECT partition_id,record_offset,status,digest FROM seen_record ORDER BY record_offset"));
                    report.put("next",host.committed(LIVE,0));
                    report.put("after",afterReview());
                    report.put("revisions",revisions(new DriverManagerDataSource(PG.getJdbcUrl(),PG.getUsername(),PG.getPassword())));
                } else report.put(args[1].split(":")[1],host.measure(args[1].split(":")[1],args[1].split(":")[0]));
                JSON.writeValue(root.resolve("observed.json").toFile(),report);
            } finally {closeClient();}
        }
    }
}
