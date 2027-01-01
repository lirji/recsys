package com.recsys.streaming.reliable;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.common.constant.ActionType;
import com.recsys.common.constant.RedisKeys;
import com.recsys.common.content.ItemCatalogReader;
import com.recsys.common.recall.RecallContext;
import com.recsys.recall.RecallProperties;
import com.recsys.recall.channel.*;
import org.apache.flink.configuration.Configuration;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.apache.flink.streaming.api.functions.source.SourceFunction;
import org.apache.flink.streaming.api.watermark.Watermark;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static com.recsys.streaming.reliable.FeatureFixture.*;
import static org.junit.jupiter.api.Assertions.*;

/** 22 独占测试宿主。实际运行现有生产拓扑，另采集各键而非依赖 JUnit 返回码。 */
public class Batch2WindowsHost extends FeatureRecoveryTest {
    static final ObjectMapper JSON = FeatureWire.mapper();
    static final String OWNER = System.getProperty("recsys.owner");
    static Path root;
    final Map<String,Object> report = new TreeMap<>();
    final List<Object> windows = new ArrayList<>();
    long previous;
    FeatureSettings live;

    String identity() throws Exception {
        try (var admin = AdminClient.create(Map.of("bootstrap.servers", KAFKA.bootstrap()))) {
            var desc = admin.describeTopics(List.of(topic)).allTopicNames().get(10, TimeUnit.SECONDS).get(topic);
            assertTrue(desc.partitions().stream().allMatch(p -> p.leader() != null && p.leader().id() >= 0));
            return admin.describeCluster().clusterId().get(10, TimeUnit.SECONDS)+":"+desc.topicId()+":"+desc.partitions().size();
        }
    }

    /** 初始装载原始历史，再逐步按实钟推进双分区水位。保持原顺序和原号，仅平移业务时间。 */
    void realtime(Path data) throws Exception {
        try(var admin=AdminClient.create(Map.of("bootstrap.servers",KAFKA.bootstrap()))) {
            admin.createPartitions(Map.of(topic,org.apache.kafka.clients.admin.NewPartitions.increaseTo(2)))
                    .all().get(10,TimeUnit.SECONDS);
        }
        installCatalog();
        var s=settings(null);
        live = new FeatureSettings(s.kafka(), topic, s.group(), projection, namespace, "6481a03d-37c1-4fc4-969c-e72e3fe1079b", true,
                s.checkpointDir(), null, s.redisHost(), s.redisPort(), s.pgUrl(), s.pgUser(), s.pgPassword(),
                600000, 20000, 30000, 120000, 10000, 3000, identity(), "v2");
        report.put("source", live.sourceIdentity());
        report.put("identity", live.fingerprint());
        report.put("projection", projection);
        long base=System.currentTimeMillis()/20000*20000;
        var fmt=new java.time.format.DateTimeFormatterBuilder().appendInstant(6).toFormatter();
        var coordinates=new ArrayList<java.util.concurrent.Future<org.apache.kafka.clients.producer.RecordMetadata>>();
        for(var line:Files.readAllLines(data.resolve("labs/events/stream.jsonl"))) {
            var row=JSON.readTree(line);
            var event=(com.fasterxml.jackson.databind.node.ObjectNode)JSON.readTree(row.get("payload").asText());
            var body=event.withObject("/behavior");
            long shifted=body.get("ts").asLong()+base-1798718400000L;
            body.put("ts",shifted);
            event.put("capturedAt",fmt.format(java.time.Instant.ofEpochMilli(shifted)));
            coordinates.add(producer.send(new org.apache.kafka.clients.producer.ProducerRecord<>(topic,
                    row.get("partition").asInt(),row.get("key").asText().getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    JSON.writeValueAsBytes(event))));
        }
        producer.flush();
        long[] offsets={0,0};
        for(var f:coordinates) {
            var sent=f.get(10,TimeUnit.SECONDS);
            assertEquals(offsets[sent.partition()]++,sent.offset());
        }
        assertArrayEquals(new long[]{1027,1027},offsets);
        var markers=new ArrayList<Object>();
        for(int step=0;step<=30;step++) {
            long stop=base+step*20000;
            Thread.sleep(Math.max(0,stop+5-System.currentTimeMillis()));
            for(int p=0;p<2;p++) {
                long ts=stop+30001;
                String marker=new String(event(3000+step*2+p,1,ts,ActionType.IMPRESSION),
                        java.nio.charset.StandardCharsets.UTF_8).replace(SOURCE,live.sourceId());
                var sent=producer.send(new org.apache.kafka.clients.producer.ProducerRecord<>(topic,p,new byte[]{49},
                        marker.getBytes(java.nio.charset.StandardCharsets.UTF_8))).get(10,TimeUnit.SECONDS);
                assertEquals(offsets[p]++,sent.offset());
                markers.add(Map.of("partition",p,"next",offsets[p],"eventMs",ts,"ackMs",System.currentTimeMillis()));
            }
            if(step==0)start(live,true);
            await(() -> windowEnd()==stop,60);
            assertEquals(step+1,windows.size());
            Files.writeString(root.resolve("samples.jsonl"),JSON.writeValueAsString(windows.getLast())+"\n",
                    StandardOpenOption.CREATE,StandardOpenOption.APPEND);
        }
        report.put("markers",markers);
    }

    @Override long windowEnd() {
        long end = super.windowEnd();
        if (live != null && end > previous) {
            // 首个观察点是完整窗口，耗尽前历史窗不具备实钟新鲜度；由独立 oracle 逐窗重放。
            if (previous == 0 && redis.zrangeWithScores(namespace+":hot", 0, -1).stream()
                    .mapToDouble(t -> t.getScore()).sum() != 2000) return end;
            var hot = new TreeMap<String, Double>();
            redis.zrangeWithScores(namespace+":hot",0,-1).forEach(t -> hot.put(t.getElement(), t.getScore()));
            var users = new TreeMap<String, Map<String,Long>>();
            var expiry = new TreeMap<String,Long>();
            for (String name : List.of("hot","users")) expiry.put(name, redis.pexpireTime(namespace+":"+name));
            for (long id=72000129; id<=72000228; id++) {
                String key = namespace+":user:"+id;
                var counts = new TreeMap<String, Long>();
                redis.hgetAll(key).forEach((k,v) -> counts.put(k, Long.parseLong(v)));
                if (!counts.isEmpty()) {
                    users.put(""+id, counts);
                    expiry.put(""+id,redis.pexpireTime(key));
                }
            }
            windows.add(Map.of("end", end, "hot", hot, "users",users, "expires", expiry,
                    "control", redis.hgetAll(namespace+":control"), "members",new TreeSet<>(redis.smembers(namespace+":users"))));
            previous = end;
        }
        return end;
    }

    /** 冻结输入按原始分区坐标解码，不经 Redis 新鲜度淘汰，独立采首次进入到空窗共 60 窗。 */
    static class Frozen implements SourceFunction<FeatureWire.Event> {
        final String file;
        final FeatureSettings settings;
        Frozen(Path file, FeatureSettings settings) { this.file=file.toString(); this.settings=settings; }
        public void cancel() {}
        public void run(SourceContext<FeatureWire.Event> ctx) throws Exception {
            var decoder = new FeatureWire(settings);
            for (var line : Files.readAllLines(Path.of(file))) {
                var row = JSON.readTree(line);
                var event = decoder.decode(new ConsumerRecord<>(settings.topic(), row.get("partition").asInt(),
                        row.get("offset").asLong(),row.get("key").asText().getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        row.get("payload").asText().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                ctx.collectWithTimestamp(event, event.ts);
            }
            ctx.emitWatermark(new Watermark(1798719000000L-1));
        }
    }

    void installCatalog() throws Exception {
        try (var c=PG.createConnection(""); var sql=c.prepareStatement("INSERT INTO item VALUES(?,?)")) {
            var categories = JSON.readTree(root.resolve("catalog.json").toFile());
            for (var it=categories.fields(); it.hasNext();) {
                var entry=it.next();
                sql.setLong(1, Long.parseLong(entry.getKey()));
                sql.setString(2, entry.getValue().asText());
                sql.executeUpdate();
            }
        }
    }

    void historical(Path data) throws Exception {
        installCatalog();
        var s=settings(null);
        var frozen = new FeatureSettings(s.kafka(), topic, s.group(), projection, namespace,
                "6481a03d-37c1-4fc4-969c-e72e3fe1079b", true, s.checkpointDir(), null, s.redisHost(), s.redisPort(),
                s.pgUrl(), s.pgUser(), s.pgPassword(),600000,20000,30000,120000,10000,3000,identity(),"v2");
        Configuration config = new Configuration();
        config.setInteger("rest.port", 0); config.setString("rest.bind-port","0");
        var env = StreamExecutionEnvironment.createLocalEnvironment(1, config);
        var stream=env.addSource(new Frozen(data.resolve("labs/events/stream.jsonl"), frozen))
                .keyBy(e -> 0).process(new FeatureWindows(frozen));
        try (var iterator=stream.executeAndCollect()) {
            while (iterator.hasNext()) windows.add(JSON.readTree(iterator.next()));
        }
    }

    /** 运行实际 HOT、TAG 通道。静态画像为空，目录只提供测试目录中与查询类别相符的行。 */
    static void reader(String[] args) throws Exception {
        var connection = new LettuceConnectionFactory("127.0.0.1", Integer.parseInt(args[1]));
        connection.afterPropertiesSet(); connection.start();
        try {
            var redis = new StringRedisTemplate(connection);
            var props = new RecallProperties();
            props.getCacheBudget().setRedisWaitMs(1000);
            var catalog = org.mockito.Mockito.mock(ItemCatalogReader.class);
            org.mockito.Mockito.when(catalog.byCategories(org.mockito.Mockito.anyCollection(), org.mockito.Mockito.anyInt()))
                .thenAnswer(call -> {
                    Collection<String> keys=call.getArgument(0);
                    return List.of(new ItemCatalogReader.CatItem(11,"old",1),
                            new ItemCatalogReader.CatItem(12,"cat",1)).stream().filter(c -> keys.contains(c.category())).toList();
                });
            var ctx = new RecallContext(1, 10, "test");
            var input = new java.io.BufferedReader(new java.io.InputStreamReader(System.in, java.nio.charset.StandardCharsets.UTF_8));
            for (String phase; (phase=input.readLine())!=null;) {
                String ns=phase.equals("selected") ? args[2] : "";
                String pin=ns.isEmpty() ? "" : args[3];
                var hot=new HotRecaller(redis,catalog,props,ns);
                try {
                    var tag=new TagRecaller(catalog,redis,props,ignored -> List.of(),ns);
                    for (var component : List.of(hot,tag)) {
                        var method=component.getClass().getDeclaredMethod("bindIdentity", String.class);
                        method.setAccessible(true); method.invoke(component,pin);
                    }
                    var window=new RealtimeWindow();
                    var result=Map.of("pid", ProcessHandle.current().pid(), "namespace",ns,
                            "hot",hot.recall(ctx,window).getFirst().itemId(),"tag",tag.recall(ctx,window).getFirst().itemId());
                    System.out.println("RX22 "+JSON.writeValueAsString(result));
                } finally {hot.close();}
            }
        } finally {connection.destroy();}
    }

    Process child(String mode, String... parameters) throws Exception {
        var args=new ArrayList<>(List.of("java","-XX:ActiveProcessorCount=2","-Xmx512m","-Drecsys.owner="+OWNER));
        java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments().stream()
                .filter(a -> a.startsWith("--add-opens=")).forEach(args::add);
        args.addAll(List.of("-cp", System.getProperty("java.class.path"),getClass().getName(),mode));
        args.addAll(Arrays.asList(parameters));
        var child=new ProcessBuilder(args).redirectError(ProcessBuilder.Redirect.INHERIT);
        if(mode.equals("writer"))child.environment().put("RX_MAPPED_PG",PG.getJdbcUrl());
        return child.start();
    }

    void switchReaders() throws Exception {
        long base=System.currentTimeMillis()/1000*1000-3000;
        send(1,1,base+100,ActionType.CLICK);
        send(2,1,base+2200,ActionType.IMPRESSION);
        start(null);
        await(() -> windowEnd()==base+2000,40);
        redis.zadd(RedisKeys.RT_HOT_RECALL,1,"9");
        redis.hset(RedisKeys.rtUser(1),"old","1");
        var readers=new ArrayList<Process>();
        try {
            for(int i=0;i<2;i++) readers.add(child("reader",""+REDIS.getMappedPort(6379),namespace,settings(null).fingerprint()));
            for(var phase:List.of("before","selected","after")) {
                for(int i=0;i<2;i++) {
                    var proc=readers.get(i);
                    proc.outputWriter().write((i==0 ? phase : "control")+"\n");
                    proc.outputWriter().flush();
                    String row;
                    do { row=Objects.requireNonNull(proc.inputReader().readLine()); } while(!row.startsWith("RX22 "));
                    windows.add(JSON.readTree(row.substring(5)));
                }
            }
        } finally {
            for(var proc:readers) {
                proc.getOutputStream().close();
                if(!proc.waitFor(5, TimeUnit.SECONDS)) proc.destroyForcibly().waitFor();
            }
        }
    }

    /** 在可恢复点之后先写出第二窗再强制退出；重启前不重置消息位点或租约。 */
    void restore() throws Exception {
        var old = settings(null);
        var stable = new FeatureSettings(old.kafka(),topic,old.group(),projection,namespace,SOURCE,true,
                old.checkpointDir(),null,old.redisHost(),old.redisPort(),old.pgUrl(),old.pgUser(),old.pgPassword(),
                4000,1000,100,180000,500,100,identity(),"v2");

        long base=System.currentTimeMillis()/1000*1000-3000;
        send(1,1,base+100,ActionType.CLICK);
        send(2,1,base+1200,ActionType.IMPRESSION);
        var proc=child("writer",root.toString());
        try {
            JSON.writeValue(proc.getOutputStream(),stable);
            await(() -> windowEnd()==base+1000,40);
            var marker=root.resolve("checkpoint.txt");
            await(() -> Files.isRegularFile(marker),45);
            String checkpoint=Files.readString(marker);
            Path metadata=Path.of(java.net.URI.create(checkpoint)).resolve("_metadata");
            assertTrue(Files.isRegularFile(metadata));
            report.put("checkpoint",metadata.getParent().getFileName().toString());
            report.put("before",redis.hgetAll(namespace+":control"));
            send(3,2,base+1300,ActionType.LIKE);
            send(4,1,base+2200,ActionType.IMPRESSION);
            await(() -> windowEnd()==base+2000,20);
            proc.destroyForcibly().waitFor();
            report.put("exit",proc.exitValue());
            report.put("ahead",redis.hgetAll(namespace+":control"));
            long remaining=redis.pttl(namespace+":lease");
            report.put("lease",remaining);
            assertTrue(remaining>0 && remaining<=60000);
            var competing=new FeatureRedisSink(stable);
            competing.open(new Configuration());
            try {
                assertThrows(IllegalStateException.class, () -> competing.publish("{}"));
            } finally { competing.close(); }
            report.put("deleted",redis.del(namespace+":hot",namespace+":user:1"));
            await(() -> !redis.exists(namespace+":lease"),65);
            report.put("expired",redis.pttl(namespace+":lease"));
            var restored = JSON.valueToTree(stable);
            ((com.fasterxml.jackson.databind.node.ObjectNode)restored).put("restore",checkpoint);
            var missing=metadata.resolveSibling("_metadata.missing");
            Files.move(metadata,missing);
            try {
                assertThrows(Exception.class, () -> start(JSON.treeToValue(restored,FeatureSettings.class),true));
            } finally { Files.move(missing,metadata); }
            assertEquals(stable.sourceIdentity(),identity());
            start(JSON.treeToValue(restored,FeatureSettings.class),true);
            await(() -> redis.zcard(namespace+":hot")==2,45);
            report.put("restored",redis.hgetAll(namespace+":control"));
            report.put("categories",redis.hgetAll(namespace+":user:1"));
            report.put("hot",List.of(redis.zscore(namespace+":hot","1"),redis.zscore(namespace+":hot","2")));
            job.cancel().get(20,TimeUnit.SECONDS); job=null;
            try (var admin=AdminClient.create(Map.of("bootstrap.servers",KAFKA.bootstrap()))) {
                admin.deleteTopics(List.of(topic)).all().get(20,TimeUnit.SECONDS);
                admin.createTopics(List.of(new org.apache.kafka.clients.admin.NewTopic(topic,1,(short)1)))
                        .all().get(20,TimeUnit.SECONDS);
            }
            report.put("original",stable.sourceIdentity());
            report.put("replacement",identity());
            assertNotEquals(stable.sourceIdentity(), identity());
            // 在同名新主题写到原位点以上，排除仅因 offset 越界导致失败。
            try(var replacement=new org.apache.kafka.clients.producer.KafkaProducer<byte[],byte[]>(
                    Map.of("bootstrap.servers",KAFKA.bootstrap(),"acks","all"),
                    new org.apache.kafka.common.serialization.ByteArraySerializer(),
                    new org.apache.kafka.common.serialization.ByteArraySerializer())) {
                for(long i=1;i<=4;i++) replacement.send(new org.apache.kafka.clients.producer.ProducerRecord<>(
                        topic,new byte[]{49},event(i,1,base+i*1000,ActionType.CLICK))).get(10,TimeUnit.SECONDS);
            }
            ((com.fasterxml.jackson.databind.node.ObjectNode)restored).put("sourceIdentity",identity());
            start(JSON.treeToValue(restored,FeatureSettings.class),true);
            var failure=assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> job.getJobExecutionResult().get(25,TimeUnit.SECONDS));
            job=null;
            boolean rejected=false;
            for(Throwable cause=failure;cause!=null;cause=cause.getCause())
                if(String.valueOf(cause.getMessage()).contains(FeatureSettings.CONFLICT)) rejected=true;
            assertTrue(rejected);
            report.put("rejected",rejected);
        } finally {
            if(proc.isAlive()) proc.destroyForcibly().waitFor();

        }
    }

    void task(String mode,Path data) throws Throwable {
        directory=Files.createTempDirectory(root,"chk-");
        previous=0;
        prepare();
        try {
            switch (mode) {
                case "window" -> {
                    realtime(data);
                    try (var admin=AdminClient.create(Map.of("bootstrap.servers",KAFKA.bootstrap()))) {
                        await(() -> {
                            try {
                                var offsets=admin.listConsumerGroupOffsets(live.group()).partitionsToOffsetAndMetadata()
                                        .get(5,TimeUnit.SECONDS);
                                var next=offsets.values().stream().map(o -> o.offset()).sorted().toList();
                                report.put("next",next);
                                return next.equals(List.of(1058L,1058L));
                            } catch (Exception failure) {return false;}
                        },30);
                    }
                }
                case "oracle" -> historical(data);
                case "switch" -> switchReaders();
                case "restore" -> restore();
                case "conflict" -> weakLiveEventCannotBeRewrittenAsClick();
                case "weak" -> weakIdentitiesExpireWithTheirWindowAndCapacityFailsClosed();
                case "boundary" -> v2IgnoresWeakSignalsDuplicatesAndLateClicksAndExpiresWindow();
                case "redis" -> actualRedisInterruptionRestartsFlinkFromCheckpointAndRestoresCurrentSnapshot();
                case "retention" -> retainedCheckpointOffsetBelowKafkaRetentionFailsInsteadOfSkippingGap();
                case "mismatch" -> checkpointIdentityChangeFailsBeforePublishingAndCapacityNeverSilentlyDrops();
                default -> throw new IllegalArgumentException();
            }
            report.put(mode,Map.of("topic",topic,"namespace",namespace,"end",windowEnd()));
        } finally {close();}
    }

    static final String CATALOG="""
        CREATE TABLE item(item_id BIGINT PRIMARY KEY,category TEXT);
        COMMENT ON TABLE item IS '联合恢复独占类目';
        COMMENT ON COLUMN item.item_id IS '物品编号';
        COMMENT ON COLUMN item.category IS '类目';
        INSERT INTO item VALUES(1,'cat'),(2,'other');
        """;
    long base;
    String checkpoint,back;
    final Map<String,Object> restart=new TreeMap<>(Map.of("name","flink_restart"));
    final long[] starts=new long[2];

    /** 双分区各保留一个真实点击和水位曝光。提交原号按 broker 确认顺序记录。 */
    List<Object> append(int step) throws Exception {
        var commits=new ArrayList<>();
        for(int p=0;p<2;p++)for(int i=0;i<2;i++){
            long id=step*4+p*2+i+1;
            var bytes=event(id,step+1,base+step*1000+(i==0?300:1200),i==0?ActionType.CLICK:ActionType.IMPRESSION);
            var ack=producer.send(new org.apache.kafka.clients.producer.ProducerRecord<>(topic,p,new byte[]{49},bytes))
                    .get(10,TimeUnit.SECONDS);
            assertEquals(step*2+i,ack.offset());
            commits.add(Map.of("commitId",JSON.readTree(bytes).get("eventId").asText(),"atMs",System.currentTimeMillis()));
        }
        return commits;
    }

    /** 保留检查点目录内部每个文件的相对身份和字节摘要，重放后复读。 */
    String manifest() throws Exception {
        var folder=Path.of(java.net.URI.create(checkpoint));
        assertTrue(Files.isRegularFile(folder.resolve("_metadata")));
        var files=new TreeMap<String,String>();
        try(var paths=Files.walk(folder)){
            for(var path:paths.filter(Files::isRegularFile).toList())
                files.put(folder.relativize(path).toString(),HexFormat.of().formatHex(
                        java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path))));
        }
        return FeatureSettings.digest(JSON.writeValueAsString(files));
    }

    List<Object> positions(FeatureSettings settings,String stage) throws Exception {
        var result=new ArrayList<>();
        try(var admin=AdminClient.create(Map.of("bootstrap.servers",KAFKA.bootstrap()))){
            var ids=identity().split(":");
            var offsets=admin.listConsumerGroupOffsets(settings.group()).partitionsToOffsetAndMetadata().get(10,TimeUnit.SECONDS);
            for(int p=0;p<2;p++){
                var part=new org.apache.kafka.common.TopicPartition(topic,p);
                var row=new TreeMap<String,Object>(Map.of("cluster",ids[0],"topic",ids[1],"group",settings.group(),"partition",""+p));
                long current=offsets.get(part).offset();
                if(stage.equals("read")){
                    row.put("earliest",admin.listOffsets(Map.of(part,org.apache.kafka.clients.admin.OffsetSpec.earliest())).partitionResult(part).get().offset());
                    row.put("end",admin.listOffsets(Map.of(part,org.apache.kafka.clients.admin.OffsetSpec.latest())).partitionResult(part).get().offset());
                    row.put("start",starts[p]);
                    row.put("appliedNext",current);
                }else{
                    row.put("next",current);
                    if(stage.equals("delta"))starts[p]=current;
                    assertEquals(stage.equals("seed")||stage.equals("delta")?2L:4L,current);
                }
                result.add(row);
            }
        }
        return result;
    }

    Map<String,Object> recover(com.fasterxml.jackson.databind.JsonNode request) throws Exception {
        var stage=request.path("stage").asText();
        var pg=request.path("pg");
        int port=pg.path("PGPORT").asInt();
        if(!"127.0.0.1".equals(pg.path("PGHOST").asText()) || port<=1024 || port>65535 || port==5432 ||
                !"features".equals(pg.path("PGDATABASE").asText()) || !"writer_features".equals(pg.path("PGUSER").asText())
                || pg.path("PGPASSWORD").asText("").isEmpty())throw new IllegalArgumentException("恢复库未绑定本域私有地址");
        String url="jdbc:postgresql://127.0.0.1:"+port+"/features";
        var result=new TreeMap<String,Object>();
        boolean seed=stage.equals("seed"), first=request.path("site").asText().equals("new");
        try(var c=java.sql.DriverManager.getConnection(url,pg.path("PGUSER").asText(),pg.path("PGPASSWORD").asText());
            var sql=c.createStatement()){
            if(seed)sql.execute(CATALOG);
            try(var rows=sql.executeQuery("SELECT item_id,category FROM item ORDER BY item_id")){
                var actual=new TreeMap<Long,String>();
                var tombstones=new ArrayList<Long>();
                while(rows.next()){
                    actual.put(rows.getLong(1),rows.getString(2));
                    if(rows.wasNull())tombstones.add(rows.getLong(1));
                }
                assertEquals(Map.of(1L,"cat",2L,"other"),actual);
                result.put("tombstones",tombstones);
                result.put("migration",FeatureSettings.digest(CATALOG+actual));
            }
        }
        if(seed){
            topic=com.recsys.common.behavior.LegacyBehaviorAccepted.LIVE_TOPIC+".test-"+UUID.randomUUID();
            namespace="feature-test:"+UUID.randomUUID();
            projection=UUID.randomUUID().toString();
            directory=Files.createDirectory(root.resolve("snapshots"));
            try(var admin=AdminClient.create(Map.of("bootstrap.servers",KAFKA.bootstrap()))){
                admin.createTopics(List.of(new org.apache.kafka.clients.admin.NewTopic(topic,2,(short)1)))
                        .all().get(20,TimeUnit.SECONDS);
            }
            base=System.currentTimeMillis()/1000*1000-5000;
            result.put("base",base);
            append(0);
        }
        var settings=new FeatureSettings(KAFKA.bootstrap(),topic,"group-"+projection,projection,namespace,SOURCE,true,
                directory.toUri().toString(),first?checkpoint:back,REDIS.getHost(),REDIS.getMappedPort(6379),url,
                pg.path("PGUSER").asText(),pg.path("PGPASSWORD").asText(),4000,1000,100,86400000,500,100,identity(),"v2");
        result.put("config",settings.fingerprint());
        if(seed){
            start(settings,true);
            await(()->windowEnd()==base+1000,45);
            checkpoint=completedCheckpoint(job,directory);
        }else if(stage.equals("delta")){
            restart.put("trigger",Map.of("atMs",System.currentTimeMillis(),"job",job.getJobID().toString(),"status",job.getJobStatus().get().name()));
            job.cancel().get(20,TimeUnit.SECONDS);
            job=null;
            result.put("commits",append(1));
            long deleted=redis.del(namespace+":hot",namespace+":user:1");
            assertEquals(2,deleted);
            restart.put("observed",Map.of("atMs",System.currentTimeMillis(),"missing",deleted,"positions",positions(settings,stage)));
        }else if(stage.equals("replay")){
            if(first)restart.put("disabled",Map.of("atMs",System.currentTimeMillis(),"checkpoint",manifest()));
            else assertEquals(2,redis.del(namespace+":hot",namespace+":user:1"));
            start(settings,true);
            await(()->windowEnd()==base+2000 && redis.zcard(namespace+":hot")==2,45);
            var next=completedCheckpoint(job,directory);
            if(first){
                back=next;
                restart.put("recovered",Map.of("atMs",System.currentTimeMillis(),"job",job.getJobID().toString(),"end",windowEnd()));
            }
            job.cancel().get(20,TimeUnit.SECONDS);
            job=null;
        }
        var hot=new TreeMap<String,Double>();
        redis.zrangeWithScores(namespace+":hot",0,-1).forEach(t->hot.put(t.getElement(),t.getScore()));
        result.put("offsets",positions(settings,stage));
        result.put("faults",List.of(restart));
        result.put("checkpoint",manifest());
        result.put("fields",Map.of("end",windowEnd(),"hot",hot,"tags",redis.hgetAll(namespace+":user:1"),
                "expires",List.of(redis.pexpireTime(namespace+":hot"),redis.pexpireTime(namespace+":user:1"),
                        redis.pexpireTime(namespace+":users"))));
        return result;
    }

    void joint() throws Exception {
        try(KAFKA;REDIS){
            for(var c:List.of(KAFKA,REDIS)){c.withLabel("recsys.owner",OWNER);c.start();}
            System.err.printf("RX13 %d %s %s %s %s %s%n",ProcessHandle.current().pid(),OWNER,KAFKA.getContainerId(),
                    KAFKA.bootstrap(),REDIS.getContainerId(),REDIS.getHost()+":"+REDIS.getMappedPort(6379));
            redis=new redis.clients.jedis.Jedis(REDIS.getHost(),REDIS.getMappedPort(6379));
            producer=new org.apache.kafka.clients.producer.KafkaProducer<>(Map.of("bootstrap.servers",KAFKA.bootstrap(),"acks","all"),
                    new org.apache.kafka.common.serialization.ByteArraySerializer(),new org.apache.kafka.common.serialization.ByteArraySerializer());
            var input=new java.io.BufferedReader(new java.io.InputStreamReader(System.in));
            try{
                for(String line;(line=input.readLine())!=null;)
                    System.out.println("RX13 "+JSON.writeValueAsString(recover(JSON.readTree(line))));
            }finally{close();}
        }
    }

    public static void main(String[] args) throws Throwable {
        if(args[0].equals("recovery")){root=Path.of(args[1]);new Batch2WindowsHost().joint();return;}
        if (args[0].equals("reader")) {reader(args);return;}
        var host=new Batch2WindowsHost();
        if (args[0].equals("writer")) {
            var file=Path.of(args[1]);
            var settings=JSON.readValue(System.in,FeatureSettings.class);
            assertEquals(Objects.requireNonNull(System.getenv("RX_MAPPED_PG")),settings.pgUrl());
            host.directory=Path.of(java.net.URI.create(settings.checkpointDir()));
            host.start(settings,true);
            String checkpoint=completedCheckpoint(host.job,host.directory);
            var marker=file.resolve("checkpoint.tmp");
            Files.writeString(marker,checkpoint);
            Files.move(marker,file.resolve("checkpoint.txt"));
            host.job.getJobExecutionResult().get();
            return;
        }
        root=Path.of(args[1]);
        var data=Path.of(args[2]);
        try (KAFKA; PG; REDIS) {
            for(var container:List.of(KAFKA,PG,REDIS)) {
                container.withLabel("recsys.owner",OWNER);
                container.start();
            }
            // 容器内部允许标准端口，宿主只能使用新容器实际映射的回环端口。
            assertTrue(Set.of("127.0.0.1","localhost").contains(PG.getHost()));
            int mapped=PG.getMappedPort(5432);
            assertTrue(mapped>1024 && mapped<=65535 && mapped!=5432);
            assertTrue(PG.getJdbcUrl().startsWith("jdbc:postgresql://"+PG.getHost()+":"+mapped+"/"));
            assertEquals(OWNER,PG.getContainerInfo().getConfig().getLabels().get("recsys.owner"));
            if(args[0].equals("oracle")) {
                new FeatureWireTest().poisonSourceKeyHistoryUnknownVersionAndFutureSkewFailClosed();
                for(String task:List.of("boundary","weak","conflict")) host.task(task,data);
            }
            if(args[0].equals("restore")) {
                for(String task:List.of("redis","retention","mismatch")) host.task(task,data);
            }
            host.task(args[0],data);
            host.report.put("windows",host.windows);
            JSON.writeValue(root.resolve("read.json").toFile(),host.report);
        }
    }
}
