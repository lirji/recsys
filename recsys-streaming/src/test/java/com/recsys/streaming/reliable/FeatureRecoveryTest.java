package com.recsys.streaming.reliable;

import com.recsys.common.behavior.LegacyBehaviorAccepted;
import com.recsys.common.constant.ActionType;
import org.apache.flink.configuration.Configuration;
import org.apache.flink.core.execution.JobClient;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.*;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import redis.clients.jedis.Jedis;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;
import static com.recsys.streaming.reliable.FeatureFixture.*;

/** 真正Flink MiniCluster关闭后从持久checkpoint启动新集群，连接真实Kafka/Redis/PG。 */
@Tag("streaming-reliability") @Testcontainers
class FeatureRecoveryTest {
    @Container static final Kafka KAFKA = new Kafka();
    @Container static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @Container static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
    @TempDir Path directory;
    String topic, namespace, projection;
    JobClient job;
    Jedis redis;
    KafkaProducer<byte[], byte[]> producer;
    @BeforeEach void prepare() throws Exception {
        topic = LegacyBehaviorAccepted.LIVE_TOPIC + ".test-" + UUID.randomUUID(); namespace = "feature-test:" + UUID.randomUUID(); projection = UUID.randomUUID().toString();
        try (var admin = AdminClient.create(Map.of("bootstrap.servers", KAFKA.bootstrap()))) {
            admin.createTopics(List.of(new NewTopic(topic, 1, (short) 1))).all().get(15, TimeUnit.SECONDS);
        }
        try (var connection = PG.createConnection(""); var statement = connection.createStatement()) {
            statement.execute("""
                CREATE TABLE IF NOT EXISTS item (item_id BIGINT PRIMARY KEY, category TEXT);
                COMMENT ON TABLE item IS '实时窗口隔离测试目录';
                COMMENT ON COLUMN item.item_id IS '物品ID';
                COMMENT ON COLUMN item.category IS '启动时冻结的类目';
                TRUNCATE item;
                INSERT INTO item VALUES (1,'cat'),(2,'other');
                """);
        }
        redis = new Jedis(REDIS.getHost(), REDIS.getMappedPort(6379));
        producer = new KafkaProducer<>(Map.of("bootstrap.servers", KAFKA.bootstrap(), "acks", "all"), new ByteArraySerializer(), new ByteArraySerializer());
    }
    @AfterEach void close() throws Exception {
        if (job != null) job.cancel().get(20, TimeUnit.SECONDS);
        producer.close(Duration.ofSeconds(5)); redis.close();
    }
    FeatureSettings settings(String restore) {
        return new FeatureSettings(KAFKA.bootstrap(), topic, "group-" + projection, projection, namespace, SOURCE, true,
                directory.toUri().toString(), restore, REDIS.getHost(), REDIS.getMappedPort(6379), PG.getJdbcUrl(), PG.getUsername(), PG.getPassword(),
                4000, 1000, 100, 60_000, 500, 100, "isolated-source:" + topic);
    }
    void start(String restore) throws Exception {
        start(settings(restore), false);
    }
    void start(FeatureSettings settings, boolean noRestart) throws Exception {
        Configuration config = new Configuration(); config.setInteger("rest.port", 0); config.setString("rest.bind-port", "0");
        config.setString("taskmanager.memory.network.min", "16mb"); config.setString("taskmanager.memory.network.max", "16mb");
        FeatureFixture.retainCheckpoints(config);
        var env = StreamExecutionEnvironment.createLocalEnvironment(1, config);
        ReliableFeatureJob.build(env, settings);
        if (noRestart) env.setRestartStrategy(org.apache.flink.api.common.restartstrategy.RestartStrategies.noRestart());
        job = env.executeAsync("feature-recovery-test");
    }
    void send(long id, long item, long ts, ActionType action) throws Exception {
        producer.send(new ProducerRecord<>(topic, "1".getBytes(java.nio.charset.StandardCharsets.UTF_8), event(id, item, ts, action))).get(10, TimeUnit.SECONDS);
    }
    long windowEnd() { String value = redis.hget(namespace + ":control", "end"); return value == null ? 0 : Long.parseLong(value); }
    /** 四槽包括水位曝光。满额仍要发布退出空窗，回收弱身份后允许下一批，超额禁止静默丢弃。 */
    @Test void weakIdentitiesExpireWithTheirWindowAndCapacityFailsClosed() throws Exception {
        long base = System.currentTimeMillis() / 1000 * 1000 - 12000;
        send(1, 1, base + 100, ActionType.PLAY);
        send(2, 1, base + 200, ActionType.CLICK);
        send(3, 1, base + 2200, ActionType.IMPRESSION);
        var s = settings(null);
        start(new FeatureSettings(s.kafka(), s.topic(), s.group(), s.projection(), s.namespace(), SOURCE, true,
                s.checkpointDir(), null, s.redisHost(), s.redisPort(), s.pgUrl(), s.pgUser(), s.pgPassword(),
                s.windowMs(), s.slideMs(), s.disorderMs(), s.freshnessMs(), s.checkpointMs(), 4,
                s.sourceIdentity(), "v2"), true);
        await(() -> windowEnd() == base + 2000, 40);
        assertEquals(1d, redis.zscore(namespace + ":hot", "1"));
        send(4, 1, base + 5200, ActionType.IMPRESSION);
        await(() -> windowEnd() == base + 5000, 20);
        assertFalse(redis.exists(namespace + ":hot"));
        assertFalse(redis.exists(namespace + ":user:1"));
        // 清理前两条后仍有两条水位事件，正好容纳新的点击及水位。
        send(5, 2, base + 5500, ActionType.CLICK);
        send(6, 1, base + 6200, ActionType.IMPRESSION);
        await(() -> windowEnd() == base + 6000, 20);
        assertEquals(1d, redis.zscore(namespace + ":hot", "2"));
        send(7, 1, base + 6300, ActionType.PLAY);
        var failure = assertThrows(java.util.concurrent.ExecutionException.class,
                () -> job.getJobExecutionResult().get(20, TimeUnit.SECONDS));
        assertTrue(chainContains(failure, FeatureSettings.CAPACITY));
        job = null;
        assertEquals(base + 6000 + s.freshnessMs(), redis.pexpireTime(namespace + ":hot"));
    }

    /** 低评分、播放虽然不贡献权重，原号也不能被改写成点击。 */
    @Test void weakLiveEventCannotBeRewrittenAsClick() throws Exception {
        long base = System.currentTimeMillis() / 1000 * 1000 - 4000;
        send(1, 1, base + 100, ActionType.PLAY);
        send(1, 1, base + 100, ActionType.CLICK);
        send(2, 1, base + 2200, ActionType.IMPRESSION);
        var s = settings(null);
        start(new FeatureSettings(s.kafka(), s.topic(), s.group(), s.projection(), s.namespace(), SOURCE, true,
                s.checkpointDir(), null, s.redisHost(), s.redisPort(), s.pgUrl(), s.pgUser(), s.pgPassword(),
                s.windowMs(), s.slideMs(), s.disorderMs(), s.freshnessMs(), s.checkpointMs(), s.maxEvents(),
                s.sourceIdentity(), "v2"), true);
        var failure = assertThrows(java.util.concurrent.ExecutionException.class,
                () -> job.getJobExecutionResult().get(20, TimeUnit.SECONDS));
        assertTrue(chainContains(failure, FeatureSettings.CONFLICT));
        job = null;
        assertNull(redis.zscore(namespace + ":hot", "1"));
    }

    @Test void v2IgnoresWeakSignalsDuplicatesAndLateClicksAndExpiresWindow() throws Exception {
        long base = System.currentTimeMillis() / 1000 * 1000 - 8000;
        send(1, 1, base + 100, ActionType.CLICK);
        send(1, 1, base + 100, ActionType.CLICK);
        send(2, 1, base + 200, ActionType.PLAY);
        send(3, 1, base + 300, ActionType.RATING);
        send(4, 1, base + 400, ActionType.LIKE);
        send(5, 1, base + 2200, ActionType.IMPRESSION);
        var s = settings(null);
        start(new FeatureSettings(s.kafka(), s.topic(), s.group(), s.projection(), s.namespace(), SOURCE, true,
                s.checkpointDir(), null, s.redisHost(), s.redisPort(), s.pgUrl(), s.pgUser(), s.pgPassword(),
                s.windowMs(), s.slideMs(), s.disorderMs(), s.freshnessMs(), s.checkpointMs(), s.maxEvents(),
                s.sourceIdentity(), "v2"), true);
        await(() -> windowEnd() >= base + 2000, 45);
        assertEquals(3d, redis.zscore(namespace + ":hot", "1"));
        assertEquals(Map.of("cat", "2"), redis.hgetAll(namespace + ":user:1"));
        send(6, 1, base + 500, ActionType.CLICK);
        send(7, 1, base + 3200, ActionType.IMPRESSION);
        await(() -> windowEnd() >= base + 3000, 20);
        assertEquals(3d, redis.zscore(namespace + ":hot", "1"));
        send(8, 1, base + 5200, ActionType.IMPRESSION);
        await(() -> windowEnd() >= base + 5000, 20);
        assertNull(redis.zscore(namespace + ":hot", "1"));
        assertTrue(redis.hgetAll(namespace + ":user:1").isEmpty());
    }

    @Test void restoredOffsetsDedupFrozenCategoriesAndRedisAheadOfCheckpointReconcile() throws Exception {
        long base = System.currentTimeMillis() / 1000 * 1000 - 4000;
        send(1, 1, base + 100, ActionType.CLICK); send(2, 2, base + 1200, ActionType.LIKE);
        send(3, 1, base + 2200, ActionType.IMPRESSION); start(null);
        await(() -> windowEnd() >= base + 2000, 45);
        assertEquals(1d, redis.zscore(namespace + ":hot", "1")); assertEquals(2d, redis.zscore(namespace + ":hot", "2"));
        String checkpoint = FeatureFixture.completedCheckpoint(job, directory);
        // checkpoint之后已完成Redis副作用：恢复旧窗口不得覆盖新窗口。
        send(4, 1, base + 2300, ActionType.CLICK); send(5, 1, base + 3200, ActionType.IMPRESSION);
        await(() -> windowEnd() >= base + 3000, 20); assertEquals(2d, redis.zscore(namespace + ":hot", "1"));
        job.cancel().get(20, TimeUnit.SECONDS); job = null;
        try (var connection = PG.createConnection(""); var statement = connection.createStatement()) { statement.execute("UPDATE item SET category='changed'"); }
        start(checkpoint);
        // 恢复的source从checkpoint继续；额外重投旧eventId也不能增加计数。
        send(1, 1, base + 100, ActionType.CLICK); send(6, 2, base + 3300, ActionType.CLICK);
        send(7, 1, base + 4200, ActionType.IMPRESSION);
        await(() -> windowEnd() >= base + 4000, 45);
        assertEquals(2d, redis.zscore(namespace + ":hot", "1")); assertEquals(3d, redis.zscore(namespace + ":hot", "2"));
        assertEquals(Map.of("cat", "2", "other", "2"), redis.hgetAll(namespace + ":user:1"));
        // 丢输出键后，处理时间心跳用checkpoint状态重建，原绝对过期不变。
        long expiry = redis.pexpireTime(namespace + ":hot"); redis.del(namespace + ":hot", namespace + ":user:1");
        await(() -> redis.zcard(namespace + ":hot") == 2, 10); assertEquals(expiry, redis.pexpireTime(namespace + ":hot"));
        // 水位之前的新身份为迟到，不回灌实时窗口。未来水位触发最终空窗清除全部旧成员。
        send(8, 1, base + 3500, ActionType.LIKE); send(9, 1, base + 5200, ActionType.IMPRESSION);
        await(() -> windowEnd() >= base + 5000, 20);
        assertEquals(1d, redis.zscore(namespace + ":hot", "1"), "迟到LIKE不应混入仍有重叠的未来窗口");
        send(10, 1, base + 10_200, ActionType.IMPRESSION);
        await(() -> windowEnd() >= base + 8000, 20);
        assertEquals(0, redis.zcard(namespace + ":hot")); assertTrue(redis.hgetAll(namespace + ":user:1").isEmpty());
    }

    @Test void checkpointIdentityChangeFailsBeforePublishingAndCapacityNeverSilentlyDrops() throws Exception {
        long base = System.currentTimeMillis() / 1000 * 1000 - 3000;
        send(1, 1, base + 100, ActionType.CLICK); send(2, 1, base + 2200, ActionType.IMPRESSION); start(null);
        await(() -> windowEnd() >= base + 2000, 40);
        String checkpoint = FeatureFixture.completedCheckpoint(job, directory);
        job.cancel().get(20, TimeUnit.SECONDS); job = null;
        var s = settings(checkpoint);
        var incompatible = new FeatureSettings(s.kafka(), s.topic(), s.group(), s.projection(), s.namespace(), s.sourceId(), true,
                s.checkpointDir(), s.restore(), s.redisHost(), s.redisPort(), s.pgUrl(), s.pgUser(), s.pgPassword(),
                s.windowMs(), s.slideMs(), s.disorderMs(), s.freshnessMs() + 1, s.checkpointMs(), s.maxEvents(), s.sourceIdentity());
        long before = windowEnd(); start(incompatible, true);
        var mismatch = assertThrows(java.util.concurrent.ExecutionException.class,
                () -> job.getJobExecutionResult().get(20, TimeUnit.SECONDS));
        assertTrue(chainContains(mismatch, FeatureSettings.CONFLICT), "必须由检查点身份冲突拒绝恢复");
        assertEquals(before, windowEnd()); job = null;
        var limited = new FeatureSettings(s.kafka(), s.topic(), s.group(), UUID.randomUUID().toString(), "capacity:" + UUID.randomUUID(), s.sourceId(), true,
                directory.resolve("capacity").toUri().toString(), null, s.redisHost(), s.redisPort(), s.pgUrl(), s.pgUser(), s.pgPassword(),
                s.windowMs(), s.slideMs(), s.disorderMs(), s.freshnessMs(), s.checkpointMs(), 1, s.sourceIdentity());
        send(3, 2, base + 2300, ActionType.LIKE); start(limited, true);
        var failure = assertThrows(java.util.concurrent.ExecutionException.class, () -> job.getJobExecutionResult().get(20, TimeUnit.SECONDS));
        assertTrue(chainContains(failure, FeatureSettings.CAPACITY)); job = null;
    }

    @Test void actualRedisInterruptionRestartsFlinkFromCheckpointAndRestoresCurrentSnapshot() throws Exception {
        long base = System.currentTimeMillis() / 1000 * 1000 - 2000;
        send(1, 1, base + 100, ActionType.CLICK); send(2, 1, base + 1200, ActionType.IMPRESSION); start(null);
        await(() -> windowEnd() >= base + 1000, 40); FeatureFixture.completedCheckpoint(job, directory);
        String priorLease = redis.get(namespace + ":lease");
        REDIS.getDockerClient().pauseContainerCmd(REDIS.getContainerId()).exec();
        try { Thread.sleep(4_000); } finally { REDIS.getDockerClient().unpauseContainerCmd(REDIS.getContainerId()).exec(); }
        redis.del(namespace + ":hot", namespace + ":user:1");
        await(() -> redis.zscore(namespace + ":hot", "1") != null, 55);
        assertEquals(1d, redis.zscore(namespace + ":hot", "1"));
        assertEquals(Map.of("cat", "1"), redis.hgetAll(namespace + ":user:1"));
        assertNotEquals(priorLease, redis.get(namespace + ":lease"), "必须真正重启sink执行器后恢复");
    }

    private static boolean chainContains(Throwable failure, String text) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) if (cause.getMessage() != null && cause.getMessage().contains(text)) return true;
        return false;
    }

    @Test void retainedCheckpointOffsetBelowKafkaRetentionFailsInsteadOfSkippingGap() throws Exception {
        long base = System.currentTimeMillis() / 1000 * 1000 - 2000;
        send(1, 1, base + 100, ActionType.CLICK); send(2, 1, base + 1200, ActionType.IMPRESSION); start(null);
        await(() -> windowEnd() >= base + 1000, 40);
        String checkpoint = FeatureFixture.completedCheckpoint(job, directory);
        job.cancel().get(20, TimeUnit.SECONDS); job = null;
        send(3, 2, base + 1300, ActionType.LIKE); send(4, 1, base + 2200, ActionType.IMPRESSION);
        try (var admin = AdminClient.create(Map.of("bootstrap.servers", KAFKA.bootstrap()))) {
            admin.deleteRecords(Map.of(new org.apache.kafka.common.TopicPartition(topic, 0),
                    org.apache.kafka.clients.admin.RecordsToDelete.beforeOffset(4))).all().get(10, TimeUnit.SECONDS);
        }
        long end = windowEnd(); start(settings(checkpoint), true);
        var failure = assertThrows(java.util.concurrent.ExecutionException.class, () -> job.getJobExecutionResult().get(20, TimeUnit.SECONDS));
        boolean found = false;
        for (Throwable cause = failure; cause != null; cause = cause.getCause())
            found |= cause instanceof org.apache.kafka.clients.consumer.OffsetOutOfRangeException;
        assertTrue(found, "保留缺口必须明确失败而不是跳过未消费记录");
        assertEquals(end, windowEnd()); job = null;
    }

    /** 22 双分区、默认窗口和独立计数。曝光推进两侧水位，不能贡献热度或刷新旧窗寿命。 */
    @Test void twoPartitionsMatchFrozenWindowAndClearAllUsers() throws Exception {
        try(var admin=AdminClient.create(Map.of("bootstrap.servers", KAFKA.bootstrap()))) {
            admin.createPartitions(Map.of(topic,org.apache.kafka.clients.admin.NewPartitions.increaseTo(2)))
                    .all().get(15,TimeUnit.SECONDS);
        }
        try(var connection=PG.createConnection("");var sql=connection.createStatement()) {
            sql.execute("TRUNCATE item");
            sql.execute("INSERT INTO item SELECT n,'family-'||(n%3) FROM generate_series(1,19) AS n");
        }
        long end=System.currentTimeMillis()/20000*20000;
        var settings=new FeatureSettings(KAFKA.bootstrap(),topic,"group-"+projection,projection,namespace,SOURCE,true,
                directory.toUri().toString(),null,REDIS.getHost(),REDIS.getMappedPort(6379),PG.getJdbcUrl(),
                PG.getUsername(),PG.getPassword(),600000,20000,30000,120000,10000,3000,"isolated-source:"+topic);
        var counts=new HashMap<Integer,Map<String,String>>();
        for(int user=1;user<=100;user++) {
            var categories=new HashMap<String,String>();
            for(int item=1;item<=20;item++) {
                int id=(user-1)*20+item;
                var key=Integer.toString(user).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                byte[] bytes=event(id,user,item,end-2001+id,ActionType.CLICK);
                producer.send(new ProducerRecord<>(topic,user%2,key,bytes));
                if(id%37==0) producer.send(new ProducerRecord<>(topic,user%2,key,bytes));
                if(item!=20) categories.merge("family-"+item%3,"1",(a,b)->Integer.toString(Integer.parseInt(a)+1));
            }
            counts.put(user,categories);
        }
        producer.flush();
        // 两个分区必须越过同一窗口末端。第二批水位单独触发删除最后一个成员的空窗。
        advanceBoth(3000,end+30001);
        start(settings,true);
        await(()->windowEnd()==end,60);
        assertEquals(20,redis.zcard(namespace+":hot"));
        for(int item=1;item<=20;item++) assertEquals(100d,redis.zscore(namespace+":hot",Integer.toString(item)));
        assertEquals(100,redis.scard(namespace+":users"));
        assertEquals(end+120000,redis.pexpireTime(namespace+":hot"));
        for(int user=1;user<=100;user++) {
            String key=namespace+":user:"+user;
            assertEquals(counts.get(user),redis.hgetAll(key));
            assertEquals(end+120000,redis.pexpireTime(key));
        }
        advanceBoth(4000,end+630001);
        await(()->windowEnd()==end+600000,60);
        assertEquals(0,redis.scard(namespace+":users"));
        assertEquals(0,redis.zcard(namespace+":hot"));
        for(int i=1;i<=100;i++) assertFalse(redis.exists(namespace+":user:"+i));
    }

    /** 传入 -Devent3.data 指向合成包副本。保留分区、原号和相对时刻，时间整体平移到当前窗口。 */
    @TestFactory List<DynamicTest> labWindows() {
        String root = System.getProperty("event3.data");
        if (root == null) return List.of();
        return List.of(DynamicTest.dynamicTest("parallel-events-v2", () -> replay(Path.of(root))));
    }

    private void replay(Path root) throws Exception {
        var json = FeatureWire.mapper();
        Path events = root.resolve("labs/events");
        var expected = json.readTree(events.resolve("windows.json").toFile());
        var categories = new HashMap<String, String>();
        try (var connection = PG.createConnection(""); var sql = connection.createStatement();
             var csv = Files.newBufferedReader(root.resolve("business/item.csv"))) {
            sql.execute("TRUNCATE item");
            sql.execute("""
                    CREATE TEMP TABLE catalog(id bigint,title text,category text,tags text,description text,popularity text,created_at text);
                    COMMENT ON TABLE catalog IS '流式样本目录中转';
                    COMMENT ON COLUMN catalog.id IS '物品号';
                    COMMENT ON COLUMN catalog.title IS '标题';
                    COMMENT ON COLUMN catalog.category IS '类目';
                    COMMENT ON COLUMN catalog.tags IS '标签';
                    COMMENT ON COLUMN catalog.description IS '描述';
                    COMMENT ON COLUMN catalog.popularity IS '热度';
                    COMMENT ON COLUMN catalog.created_at IS '创建时刻';
                    """);
            connection.unwrap(org.postgresql.PGConnection.class).getCopyAPI().copyIn("COPY catalog FROM STDIN CSV HEADER", csv);
            sql.execute("INSERT INTO item SELECT id, category FROM catalog");
            try (var rows = sql.executeQuery("SELECT item_id,category FROM item")) {
                while (rows.next()) categories.put(rows.getString(1), rows.getString(2));
            }
        }
        try (var admin = AdminClient.create(Map.of("bootstrap.servers", KAFKA.bootstrap()))) {
            admin.createPartitions(Map.of(topic, org.apache.kafka.clients.admin.NewPartitions.increaseTo(2)))
                    .all().get(15, TimeUnit.SECONDS);
        }
        long frozen = expected.at("/full/end").asLong();
        long end = System.currentTimeMillis() / 20000 * 20000;
        var settings = new FeatureSettings(KAFKA.bootstrap(), topic, "group-" + projection, projection, namespace,
                expected.get("sourceId").asText(), true, directory.toUri().toString(), null, REDIS.getHost(),
                REDIS.getMappedPort(6379), PG.getJdbcUrl(), PG.getUsername(), PG.getPassword(),
                600000, 20000, 30000, 120000, 2000, 3000, "isolated-source:" + topic, "v2");
        var unique = new HashMap<String, com.fasterxml.jackson.databind.JsonNode>();
        int[] offsets = new int[2];
        int duplicates = 0;
        var fmt = new java.time.format.DateTimeFormatterBuilder().appendInstant(6).toFormatter();
        for (var line : Files.readAllLines(events.resolve("stream.jsonl"))) {
            var row = json.readTree(line);
            int p = row.get("partition").asInt();
            assertEquals(offsets[p]++, row.get("offset").asInt());
            var payload = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(row.get("payload").asText());
            var b = payload.withObject("/behavior");
            assertEquals("CLICK", b.get("action").asText());
            long shifted = b.get("ts").asLong() + end - frozen;
            b.put("ts", shifted);
            payload.put("capturedAt", fmt.format(java.time.Instant.ofEpochMilli(shifted)));
            var prior = unique.putIfAbsent(payload.get("eventId").asText(), payload);
            if (prior != null) { assertEquals(prior, payload); duplicates++; }
            producer.send(new ProducerRecord<>(topic, p, row.get("key").asText().getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    json.writeValueAsBytes(payload)));
        }
        producer.flush();
        assertArrayEquals(new int[]{1027, 1027}, offsets);
        assertEquals(2000, unique.size());
        assertEquals(54, duplicates);
        System.out.printf("EVENT3 next=%s unique=%d duplicate=%d namespace=%s identity=%s%n",
                Arrays.toString(offsets), unique.size(), duplicates, namespace, settings.fingerprint());
        // 两个分区分别推进。只用曝光发水位，不给基准增加额外点击。
        for (int step = 0; step <= 30; step++) {
            long stop = end + step * 20000L;
            for (int p = 0; p < 2; p++) {
                var marker = new String(event(3000 + step * 2 + p, 1, stop + 30001, ActionType.IMPRESSION),
                        java.nio.charset.StandardCharsets.UTF_8).replace(SOURCE, settings.sourceId());
                var meta = producer.send(new ProducerRecord<>(topic, p, new byte[]{49},
                        marker.getBytes(java.nio.charset.StandardCharsets.UTF_8))).get(10, TimeUnit.SECONDS);
                assertEquals(offsets[p]++, meta.offset());
            }
            if (step == 0) start(settings, true);
            await(() -> windowEnd() == stop, 60);
            var hot = new TreeMap<String, Integer>();
            var users = new TreeMap<String, Map<String, Integer>>();
            for (var record : unique.values()) {
                var b = record.get("behavior");
                long ts = b.get("ts").asLong();
                if (ts >= stop || ts < stop - 600000) continue;
                String item = b.get("itemId").asText();
                hot.merge(item, 1, Integer::sum);
                String category = categories.get(item);
                if (category != null) users.computeIfAbsent(b.get("userId").asText(), key -> new TreeMap<>())
                        .merge(category, 1, Integer::sum);
            }
            if (step == 0 || step == 30) {
                var golden = expected.get(step == 0 ? "full" : "empty");
                assertEquals(golden.get("hot"), json.valueToTree(hot));
                assertEquals(golden.get("users"), json.valueToTree(users));
            }
            assertEquals(settings.fingerprint(), redis.hget(namespace + ":control", "identity"));
            assertEquals(Long.toString(stop + settings.freshnessMs()), redis.hget(namespace + ":control", "expires"));
            assertEquals(hot.size(), redis.zcard(namespace + ":hot"));
            hot.forEach((item, score) -> assertEquals(score.doubleValue(), redis.zscore(namespace + ":hot", item), item));
            assertEquals(users.keySet(), redis.smembers(namespace + ":users"));
            for (long id = 72000129; id <= 72000228; id++) {
                var counts = new TreeMap<String, Integer>();
                String key = namespace + ":user:" + id;
                redis.hgetAll(key).forEach((k, v) -> counts.put(k, Integer.valueOf(v)));
                assertEquals(users.getOrDefault(Long.toString(id), Map.of()), counts, key);
                if (!counts.isEmpty()) assertEquals(stop + 120000, redis.pexpireTime(key));
            }
            System.out.printf("EVENT3 end=%d next=%s hot=%d categories=%d users=%d diff=0 digest=%s%n", stop,
                    Arrays.toString(offsets), hot.values().stream().mapToInt(i -> i).sum(),
                    users.values().stream().flatMap(m -> m.values().stream()).mapToInt(i -> i).sum(), users.size(),
                    redis.hget(namespace + ":control", "digest"));
        }
    }

    private void advanceBoth(int id,long timestamp) throws Exception {
        for(int partition=0;partition<2;partition++) {
            int user=partition+2;
            var key=Integer.toString(user).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            producer.send(new ProducerRecord<>(topic,partition,key,event(id+partition,user,1,timestamp,
                    ActionType.IMPRESSION))).get(10,TimeUnit.SECONDS);
        }
    }
}
