package com.recsys.behavior.events;

import com.recsys.behavior.events.BehaviorEventRepository.Destination;
import com.recsys.behavior.personal.*;
import com.recsys.behavior.persistence.mapper.primary.PersonalOutboxMapper;
import com.recsys.common.personal.*;
import com.recsys.common.behavior.LegacyBehaviorAccepted;
import com.recsys.recengine.filter.*;
import com.recsys.recengine.filter.seen.*;
import com.recsys.persistence.spring.SpringSqlSessions;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.clients.admin.*;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.*;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.env.MockEnvironment;
import org.testcontainers.containers.*;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

/** 独占行为库和引擎读模型、真实 Kafka、Redis。此处资格由隔离夹具签发，浏览器另行验证。 */
@Tag("behavior-reliability") @Testcontainers
class PersonalChainIntegrationTest {
    @Container static final PostgreSQLContainer<?> PG=new PostgreSQLContainer<>("postgres:16-alpine");
    @Container static final BehaviorEventsKafkaTest.KafkaFixture KAFKA=new BehaviorEventsKafkaTest.KafkaFixture();
    @Container static final GenericContainer<?> REDIS=new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @Test void qualifiedClickIsDeliveredOnceAndIsolationSurvivesPhysicalRedelivery() throws Exception {
        var fixture=new VerifiedReceiptPostgresTest();
        fixture.setup(PG);
        var click=fixture.click();
        var seen=fixture.visible();
        assertFalse(fixture.service.submit(fixture.p,click).qualified());
        assertTrue(fixture.service.submit(fixture.p,seen).qualified());
        assertTrue(fixture.service.submit(fixture.p,click).qualified());
        assertTrue(fixture.service.submit(fixture.p,fixture.click()).qualified());
        verify(PG,KAFKA,REDIS,fixture.f,fixture.p.scope(),7,42,1);
    }

    /** 从已提交的唯一点击开始，检查两个主题、物理重复、完整读模型和重开消费者。 */
    static void verify(PostgreSQLContainer<?> pg,BehaviorEventsKafkaTest.KafkaFixture kafka,GenericContainer<?> redisHost,
                       BehaviorEventsFixture f,String scope,long user,long item,int visibleCount) throws Exception {
        String topic=PersonalStreams.topic(LegacyBehaviorAccepted.LIVE_TOPIC,"ISOLATED",scope);
        String visible=PersonalStreams.topic(PersonalStreams.VISIBLE,"ISOLATED",scope);
        String group="verified-chain-"+UUID.randomUUID();
        var env=new MockEnvironment().withProperty("spring.kafka.bootstrap-servers",kafka.bootstrap());
        assertEquals(1,f.count("user_behavior"));assertEquals(1,f.count("behavior_event_outbox"));
        try(var admin=Admin.create(Map.of("bootstrap.servers",kafka.bootstrap(),"default.api.timeout.ms",5000,"request.timeout.ms",5000,"retries",3))) {
            var config=Map.of("cleanup.policy","delete","retention.ms","-1","max.message.bytes","1048576");
            admin.createTopics(List.of(new NewTopic(topic,1,(short)1).configs(config),new NewTopic(visible,1,(short)1).configs(config)))
                    .all().get(15,TimeUnit.SECONDS);
            String event=f.lastId();
            var owner=f.repo.claim(Destination.LIVE).orElseThrow();
            try(var producer=new KafkaProducer<String,String>(BehaviorEventConfiguration.producerProperties(env))) {
                var relay=new PersonalEventRelay(f.sessions.getMapper(PersonalOutboxMapper.class),
                        new PersonalOutboxMapper.Lane(scope,"ISOLATED"),producer);
                for(int i=0;i<visibleCount;i++)
                    assertEquals(PersonalEventRelay.Result.PUBLISHED,relay.relayOne());
                assertEquals(PersonalEventRelay.Result.EMPTY,relay.relayOne());
                for(String wrong:List.of("behavior-accepted-v1",topic+"-other",topic.replace("ISOLATED","VERIFIED_VISIBLE"))) {
                    var invalid=new BehaviorKafkaPublisher(producer,Destination.LIVE,wrong);
                    assertThrows(IllegalArgumentException.class,()->invalid.publish(owner));
                }
                var publisher=new BehaviorKafkaPublisher(producer,Destination.LIVE,topic);
                // 模拟相同逻辑事件的 broker 确认丢失。真实租约超时恢复另由可靠行为专项覆盖。
                publisher.publish(owner);
                publisher.publish(owner);
                assertTrue(f.repo.published(owner));
                assertEquals("PUBLISHED",f.state(event));
            }
            var tp=new TopicPartition(topic,0);
            var vp=new TopicPartition(visible,0);
            var offsets=admin.listOffsets(Map.of(tp,OffsetSpec.latest(),vp,OffsetSpec.latest())).all().get(10,TimeUnit.SECONDS);
            assertEquals((long)visibleCount,offsets.get(vp).offset());assertEquals(2L,offsets.get(tp).offset());
            String schema="personal_seen_"+UUID.randomUUID().toString().replace("-","");
            f.jdbc.execute("CREATE SCHEMA "+schema);
            var engine=new DriverManagerDataSource(pg.getJdbcUrl()+(pg.getJdbcUrl().contains("?")?"&":"?")+"currentSchema="+schema,
                    pg.getUsername(),pg.getPassword());
            try(var connection=engine.getConnection();var statement=connection.createStatement()) {
                statement.execute("SET recsys.migration_sha256='"+SeenRecoveryRepository.migrationSha256()+"'");
                statement.execute(new ClassPathResource(SeenRecoveryRepository.MIGRATION).getContentAsString(StandardCharsets.UTF_8));
            }
            var sessions=new SqlSessionTemplate(SpringSqlSessions.create(engine,"classpath*:mapper/recengine/primary/SeenRecoveryMapper.xml"));
            var redisFactory=new LettuceConnectionFactory(new RedisStandaloneConfiguration(redisHost.getHost(),redisHost.getMappedPort(6379)),
                    LettuceClientConfiguration.builder().commandTimeout(Duration.ofSeconds(1)).shutdownTimeout(Duration.ofMillis(100))
                            .clientOptions(io.lettuce.core.ClientOptions.builder().socketOptions(io.lettuce.core.SocketOptions.builder()
                                    .connectTimeout(Duration.ofSeconds(1)).build()).build()).build());
            redisFactory.afterPropertiesSet();redisFactory.start();
            try {
                // 单节点首次消费时代理还在创建 __consumer_offsets，先等协调器真正就绪。
                long ready=System.nanoTime()+Duration.ofSeconds(30).toNanos();
                while(true) {
                    try {
                        admin.describeConsumerGroups(List.of(group)).all().get(5,TimeUnit.SECONDS);
                        break;
                    } catch(java.util.concurrent.ExecutionException failed) {
                        if(failed.getCause() instanceof org.apache.kafka.common.errors.GroupIdNotFoundException) break;
                        if(System.nanoTime()>=ready) throw failed;
                        Thread.sleep(250);
                    }
                }
                var redis=new StringRedisTemplate(redisFactory);
                var db=new JdbcTemplate(engine);
                new org.springframework.boot.test.context.runner.ApplicationContextRunner()
                        .withUserConfiguration(SeenItemsConsumer.class,SeenConsumerConfiguration.class,ReplicaSeenItemsSource.class)
                        .withBean("sqlSessionTemplate",SqlSessionTemplate.class,()->sessions).withBean(StringRedisTemplate.class,()->redis)
                        .withPropertyValues("spring.kafka.bootstrap-servers="+kafka.bootstrap(),"recsys.behavior.seen.recovery-enabled=true",
                                "recsys.behavior.seen-source=replica","recsys.behavior.seen.live-topic="+topic,"recsys.behavior.seen.live-group="+group)
                        .run(context->{
                            assertNull(context.getStartupFailure());
                            var service=context.getBean("liveSeenRecoveryService",SeenRecoveryService.class);
                            var control=context.getBean("liveSeenListenerControl",SeenListenerControl.class);
                            var init=UUID.randomUUID();
                            service.initialize(init,SeenOffsetInitializer.Mode.EARLIEST_RETAINED,"owner","隔离来源回执链");
                            assertEquals("SUCCEEDED",service.advance(init).status());
                            control.start();
                            long deadline=System.nanoTime()+Duration.ofSeconds(40).toNanos();
                            while(true) {
                                var snapshot=admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata().get(5,TimeUnit.SECONDS);
                                if(snapshot.get(tp)!=null && snapshot.get(tp).offset()==2) break;
                                assertTrue(System.nanoTime()<deadline);Thread.sleep(100);
                            }
                            control.stop();
                            assertEquals(Set.of(item),context.getBean(ReplicaSeenItemsSource.class).seenItems(user));
                            assertEquals(2,db.queryForObject("SELECT count(*) FROM seen_record WHERE stream='LIVE' AND status='APPLIED'",Integer.class));
                            var copies=db.queryForList("SELECT value_bytes FROM seen_record");
                            for(var copy:copies) assertArrayEquals(f.payload(event).getBytes(StandardCharsets.UTF_8),(byte[])copy.get("value_bytes"));
                            control.start();
                            assertEquals(Set.of(item),context.getBean(ReplicaSeenItemsSource.class).seenItems(user));
                            control.stop();
                            System.out.println("PERSONAL_CHAIN visible=1 behavior=1 logical=1 kafkaCopies=2 partition=0 committed=2 seen=1");
                        });
            } finally { redisFactory.destroy(); }
        }
    }
}
