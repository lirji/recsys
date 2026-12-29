package com.recsys.streaming.reliable;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.common.personal.*;
import com.recsys.common.personal.PersonalSession.*;
import org.apache.flink.configuration.Configuration;
import org.apache.flink.core.execution.JobClient;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import redis.clients.jedis.Jedis;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static com.recsys.streaming.reliable.FeatureFixture.await;
import static com.recsys.common.personal.PersonalSession.*;
import static org.junit.jupiter.api.Assertions.*;

/** 独立 Flink、Kafka 与 Redis 验证会话乱序、关闭优先级和旧检查点恢复。 */
@Tag("streaming-reliability") @Testcontainers
class SessionProjectionTest {
    @Container static final FeatureFixture.Kafka KAFKA=new FeatureFixture.Kafka();
    @Container static final GenericContainer<?> REDIS=new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
    @TempDir Path directory;
    final String scope="s"+UUID.randomUUID().toString().replace("-","");
    final UUID ref=UUID.randomUUID();
    final long start=System.currentTimeMillis()-10_000;
    final String key=key(scope,"ISOLATED",ref);
    final String source=PersonalIdentity.reference("test");
    final SessionProjection.Settings settings=new SessionProjection.Settings(scope,"ISOLATED",source,REDIS.getHost(),REDIS.getMappedPort(6379));

    String event(long version,String item,boolean active) throws Exception {
        long now=start+1000*version;
        var snapshot=new Snapshot(VERSION,"ISOLATED",ref,version,start,active?now+IDLE_MS:now,start+MAX_MS,active,
                active?List.of(new Point(item,category("Film"),now,true,5000,0)):List.of());
        return new ObjectMapper().writeValueAsString(Map.of("schemaVersion",1,"eventId",UUID.randomUUID(),
                "sourceId",source,"scope",scope,"aggregateType","SESSION","aggregateId",ref,"version",version,
                "occurredAt",now,"causationId",UUID.randomUUID(),"payload",snapshot));
    }

    @Test void generationAndAbsoluteExpirationAreAtomic() throws Exception {
        var sink=new SessionProjection(settings);
        sink.open(new Configuration());
        try(var redis=new Jedis(settings.host(),settings.port())) {
            String next=event(3,"7",true);
            assertTrue(sink.apply(next));
            long ttl=redis.pttl(key);
            assertTrue(ttl>0 && ttl<IDLE_MS);
            assertFalse(sink.apply(next));
            assertFalse(sink.apply(event(2,"1",true)));
            assertTrue(redis.pttl(key)<=ttl);
            assertThrows(IllegalStateException.class,()->sink.apply(event(3,"9",true)));
            assertThrows(IllegalArgumentException.class,()->sink.apply(next.replace(source,PersonalIdentity.reference("other"))));
            assertThrows(IllegalArgumentException.class,()->sink.apply(next.replace("ISOLATED","VERIFIED_VISIBLE")));
            assertTrue(sink.apply(event(4,"7",false)));
            assertFalse(sink.apply(next));
            assertNull(redis.hget(key,"snapshot"));
            assertThrows(IllegalStateException.class,()->sink.apply(event(5,"7",true)));
        } finally { sink.close(); }
    }

    JobClient start(String restore) throws Exception {
        Configuration config=new Configuration();
        config.setInteger("rest.port",0);config.setString("rest.bind-port","0");
        config.setString("taskmanager.memory.network.min","16mb");config.setString("taskmanager.memory.network.max","16mb");
        var env=StreamExecutionEnvironment.createLocalEnvironment(1,config);
        SessionProjectionJob.build(env,settings,KAFKA.bootstrap(),directory.toUri().toString(),restore);
        env.enableCheckpointing(1000);
        env.setRestartStrategy(org.apache.flink.api.common.restartstrategy.RestartStrategies.noRestart());
        return env.executeAsync("session-projection-recovery-test");
    }
    String checkpoint(long after) throws Exception {
        String[] latest={null};
        await(()->{
            try(var files=Files.walk(directory)) {
                latest[0]=files.filter(file->file.getFileName().toString().equals("_metadata"))
                        .filter(file->file.toFile().lastModified()>after).max(Comparator.comparing(Path::toString))
                        .map(file->file.getParent().toUri().toString()).orElse(null);
            } catch(Exception failed) {return false;}
            return latest[0]!=null;
        },40);
        return latest[0];
    }
    @Test void restartAtCheckpointDoesNotRestoreDeletedInterest() throws Exception {
        try(var admin=AdminClient.create(Map.of("bootstrap.servers",KAFKA.bootstrap()))) {
            admin.createTopics(List.of(new NewTopic(settings.topic(),1,(short)1))).all().get(15,TimeUnit.SECONDS);
        }
        try(var producer=new KafkaProducer<>(Map.of("bootstrap.servers",KAFKA.bootstrap(),"acks","all"),new StringSerializer(),new StringSerializer());
            var redis=new Jedis(settings.host(),settings.port())) {
            String active=event(3,"7",true);
            var job=start(null);
            String restore;
            try {
                for(var raw:List.of(active,event(2,"9",true),active)) {
                    producer.send(new ProducerRecord<>(settings.topic(),ref.toString(),raw)).get(15,TimeUnit.SECONDS);
                }
                await(()->"3".equals(redis.hget(key,"generation")),45);
                restore=checkpoint(System.currentTimeMillis());
                producer.send(new ProducerRecord<>(settings.topic(),ref.toString(),event(4,"7",false))).get(15,TimeUnit.SECONDS);
                await(()->"CLOSED".equals(redis.hget(key,"state")),25);
            } finally { job.cancel().get(20,TimeUnit.SECONDS); }
            producer.send(new ProducerRecord<>(settings.topic(),ref.toString(),active)).get(15,TimeUnit.SECONDS);
            var resumed=start(restore);
            try {
                // 重放关闭前的旧兴趣，再提交另一会话事件作为同分区消费进度证明。
                UUID next=UUID.randomUUID();
                producer.send(new ProducerRecord<>(settings.topic(),next.toString(),active.replace(ref.toString(),next.toString()))).get(15,TimeUnit.SECONDS);
                await(()->"3".equals(redis.hget(key(scope,"ISOLATED",next),"generation")),45);
                assertEquals("CLOSED",redis.hget(key,"state"));
                assertNull(redis.hget(key,"snapshot"));assertEquals("4",redis.hget(key,"generation"));
            } finally { resumed.cancel().get(20,TimeUnit.SECONDS); }
        }
    }
}
