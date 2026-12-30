package com.recsys.recengine.filter.seen;

import com.recsys.persistence.spring.SpringSqlSessions;
import com.recsys.recengine.filter.SeenItemsConsumer;
import com.recsys.recengine.persistence.mapper.primary.SeenRecoveryMapper;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import org.apache.kafka.clients.admin.*;
import org.apache.kafka.clients.producer.*;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.testcontainers.containers.*;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import com.github.dockerjava.api.command.InspectContainerResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import static org.junit.jupiter.api.Assertions.*;

/** 仅独占PG schema/Kafka topic/Redis端口；真实产品配置和listener，无测试Sink。 */
class SeenRecoveryFixture {
    final DriverManagerDataSource ds;
    final JdbcTemplate jdbc;
    final SeenRecoveryRepository repo;
    final SeenRecoveryMapper mapper;
    final SeenMessageDecoder decoder=new SeenMessageDecoder();
    SeenRecoveryFixture(PostgreSQLContainer<?> pg) throws Exception {
        this(schema(pg));migrate();repo.verifySchema();
    }
    SeenRecoveryFixture(DriverManagerDataSource source) throws Exception {
        ds=source;jdbc=new JdbcTemplate(ds);
        var sessions=new SqlSessionTemplate(SpringSqlSessions.create(ds,"classpath*:mapper/recengine/primary/SeenRecoveryMapper.xml"));
        mapper=sessions.getMapper(SeenRecoveryMapper.class);repo=new SeenRecoveryRepository(sessions,new DataSourceTransactionManager(ds));
    }
    static DriverManagerDataSource schema(PostgreSQLContainer<?> pg) {
        var jdbc=new JdbcTemplate(new DriverManagerDataSource(pg.getJdbcUrl(),pg.getUsername(),pg.getPassword()));
        String name="seen_"+UUID.randomUUID().toString().replace("-","");jdbc.execute("CREATE SCHEMA "+name);
        return new DriverManagerDataSource(pg.getJdbcUrl()+(pg.getJdbcUrl().contains("?")?"&":"?")+"currentSchema="+name,pg.getUsername(),pg.getPassword());
    }
    void migrate() throws Exception {
        try(var in=new ClassPathResource(SeenRecoveryRepository.MIGRATION).getInputStream();var c=ds.getConnection();var s=c.createStatement()) {
            s.execute("SET recsys.migration_sha256='"+SeenRecoveryRepository.migrationSha256()+"'");s.execute(new String(in.readAllBytes(),StandardCharsets.UTF_8));
        }
    }
    static String topic() {return "behavior-events.seen-"+UUID.randomUUID();}
    static String group() {return "seen-test-"+UUID.randomUUID();}
    static KafkaProperties kafka(String bootstrap) {var p=new KafkaProperties();p.setBootstrapServers(List.of(bootstrap));return p;}
    static Admin admin(String bootstrap) {return Admin.create(Map.of("bootstrap.servers",bootstrap,"default.api.timeout.ms",5000,"request.timeout.ms",5000,"retries",3));}
    /** 故障注入命令只发一次。管理请求丢失确认时以独立只读客户端核实最终状态。 */
    private static void fixtureChange(String bootstrap, CheckedWrite write, CheckedRead observed) throws Exception {
        try(var a=admin(bootstrap)) {
            try { write.run(a); }
            catch(java.util.concurrent.ExecutionException failed) {
                if(!(failed.getCause() instanceof org.apache.kafka.common.errors.TimeoutException)) throw failed;
            } catch(java.util.concurrent.TimeoutException timeout) {
                // 未知结果不得重发，下面仍必须验证精确的后置条件。
            }
        }
        long deadline=System.nanoTime()+Duration.ofSeconds(20).toNanos();
        try(var reader=admin(bootstrap)) {
            do {
                try { if(observed.ready(reader)) return; }
                catch(java.util.concurrent.ExecutionException failed) {
                    if(!(failed.getCause() instanceof org.apache.kafka.common.errors.RetriableException)) throw failed;
                } catch(java.util.concurrent.TimeoutException timeout) {
                    // 只重查故障注入的后置状态，不重试产品操作。
                }
                Thread.sleep(200);
            } while(System.nanoTime()<deadline);
        }
        fail("独占 Kafka 故障注入状态尚未核实");
    }
    private interface CheckedWrite { void run(Admin a) throws Exception; }
    private interface CheckedRead { boolean ready(Admin a) throws Exception; }

    static void topic(String bootstrap,String topic,int partitions) throws Exception {
        var config=Map.of("cleanup.policy","delete","retention.ms","-1","max.message.bytes","1048576");
        fixtureChange(bootstrap,a->a.createTopics(List.of(new NewTopic(topic,partitions,(short)1).configs(config)))
                .all().get(10,TimeUnit.SECONDS),a->{
            var t=a.describeTopics(List.of(topic)).allTopicNames().get(5,TimeUnit.SECONDS).get(topic);
            return t!=null && t.partitions().size()==partitions && t.partitions().stream()
                    .allMatch(p->p.leader()!=null && p.leader().id()>=0 && p.isr().contains(p.leader()));
        });
    }

    static void removeTopic(String bootstrap,String topic) throws Exception {
        fixtureChange(bootstrap,a->a.deleteTopics(List.of(topic)).all().get(10,TimeUnit.SECONDS),
                a->!a.listTopics().names().get(5,TimeUnit.SECONDS).contains(topic));
    }

    static void truncateTopic(String bootstrap,String topic,long offset) throws Exception {
        var tp=new TopicPartition(topic,0);
        fixtureChange(bootstrap,a->a.deleteRecords(Map.of(tp,RecordsToDelete.beforeOffset(offset)))
                .all().get(10,TimeUnit.SECONDS),a->a.listOffsets(Map.of(tp,OffsetSpec.earliest()))
                .partitionResult(tp).get(5,TimeUnit.SECONDS).offset()==offset);
    }
    /** broker 进程就绪早于组协调器。只读检查独占测试组，不重试被测写入。 */
    static void awaitCoordinator(String bootstrap, String group) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (true) {
            try (var client = admin(bootstrap)) {
                client.describeConsumerGroups(List.of(group)).all().get(5, TimeUnit.SECONDS);
                return;
            } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException failure) {
                if (failure.getCause() instanceof org.apache.kafka.common.errors.GroupIdNotFoundException) return;
                System.out.println("TEST_GROUP_READINESS " + failure);
                assertTrue(System.nanoTime() < deadline, "测试 Kafka 协调器未就绪");
                Thread.sleep(300);
            }
        }
    }

    static long send(String bootstrap,String topic,int partition,byte[] key,byte[] value) throws Exception {
        try(var p=new KafkaProducer<byte[],byte[]>(Map.of("bootstrap.servers",bootstrap,"key.serializer",ByteArraySerializer.class,"value.serializer",ByteArraySerializer.class,"acks","all","max.block.ms",5000))) {
            p.send(new ProducerRecord<>(topic,partition,key,value)).get(10,TimeUnit.SECONDS);
            return System.currentTimeMillis();
        }
    }
    static byte[] positive(long user,long item) {return ("{\"userId\":"+user+",\"itemId\":"+item+",\"action\":\"CLICK\"}").getBytes(StandardCharsets.UTF_8);}
    private static Admin observer;
    private static String observerBootstrap;
    static synchronized void closeObserver() {if(observer!=null)observer.close(Duration.ofSeconds(2));observer=null;observerBootstrap=null;}
    static synchronized Long offset(String bootstrap,String group,String topic,int partition) {
        if(observer==null || !bootstrap.equals(observerBootstrap)){closeObserver();observer=admin(bootstrap);observerBootstrap=bootstrap;}
        try {var o=observer.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata().get(5,TimeUnit.SECONDS).get(new TopicPartition(topic,partition));return o==null?null:o.offset();}
        catch(Exception e){throw new AssertionError(e);}
    }
    SeenRecord at(SeenStream stream,int partition,long offset) {return mapper.coordinate(stream.name(),partition,offset);}
    SeenRecord at(int partition,long offset) {return mapper.coordinate("LEGACY",partition,offset);}
    static void await(BooleanSupplier condition,int seconds) throws Exception {
        long deadline=System.nanoTime()+Duration.ofSeconds(seconds).toNanos();while(!condition.getAsBoolean()){assertTrue(System.nanoTime()<deadline,"等待真实状态超时");Thread.sleep(50);}
    }
    static LettuceConnectionFactory redisFactory(String host,int port) {
        var config=LettuceClientConfiguration.builder().commandTimeout(Duration.ofMillis(400)).shutdownTimeout(Duration.ofMillis(100))
                .clientOptions(ClientOptions.builder().socketOptions(SocketOptions.builder().connectTimeout(Duration.ofMillis(400)).build()).build()).build();
        var factory=new LettuceConnectionFactory(new RedisStandaloneConfiguration(host,port),config);factory.afterPropertiesSet();factory.start();return factory;
    }
    Runtime runtime(String bootstrap,String topic,String group,String host,int port) {return new Runtime(bootstrap,topic,group,host,port,null,null);}
    Runtime runtime(SeenStream stream,String bootstrap,String topic,String group,String host,int port) {return new Runtime(stream,bootstrap,topic,group,host,port,null,null);}
    class Runtime implements AutoCloseable {
        final LettuceConnectionFactory redisFactory;final StringRedisTemplate redis;final SeenOffsetInitializer offsets;
        final SeenProjectionService projection;final SeenRecoveryService recovery;final SeenConsumerErrorHandler errors;final SeenListenerControl listener;
        Runtime(String bootstrap,String topic,String group,String host,int port,SeenProjectionService.Probe probe,String fault) {
            this(SeenStream.LEGACY,bootstrap,topic,group,host,port,probe,fault);
        }
        Runtime(SeenStream stream,String bootstrap,String topic,String group,String host,int port,SeenProjectionService.Probe probe,String fault) {
            redisFactory=redisFactory(host,port);redis=new StringRedisTemplate(redisFactory);
            var props=SeenConsumerConfiguration.consumerProperties(kafka(bootstrap));
            offsets=new SeenOffsetInitializer(repo,admin(bootstrap),props,stream.name(),topic,group) {
                @Override protected void afterOffsets(SeenRecoveryMapper.Command claim) {if("INIT".equals(fault))java.lang.Runtime.getRuntime().halt(73);}
            };
            projection=probe==null?new SeenProjectionService(repo,decoder,redis) {
                @Override public void applyRedis(SeenMessageDecoder.Decoded d) {super.applyRedis(d);if("RECOVERY".equals(fault))java.lang.Runtime.getRuntime().halt(73);}
            }:new SeenProjectionService(repo,decoder,redis,probe);
            recovery=new SeenRecoveryService(repo,offsets,projection,decoder,true,stream);errors=new SeenConsumerErrorHandler(repo,Map.of(group,stream));
            var beans=new DefaultListableBeanFactory();beans.registerSingleton("projection",projection);
            SeenListenerControl.Listener consumer;
            if(stream==SeenStream.LEGACY)consumer=new SeenItemsConsumer(beans.getBeanProvider(SeenProjectionService.class),topic)::onEvent;
            else consumer=new VersionedSeenItemsConsumer(stream,projection)::onEvent;
            listener=new SeenListenerControl(SeenConsumerConfiguration.factory(props,errors),stream,consumer,repo,offsets,topic,group,false);
        }
        void initialize() {var id=UUID.randomUUID();recovery.initialize(id,SeenOffsetInitializer.Mode.EARLIEST_RETAINED,"test-owner","独占初始化");assertEquals("SUCCEEDED",recovery.advance(id).status());}
        @Override public void close() {listener.stop();errors.close();offsets.close();redisFactory.destroy();}
    }
    static class KafkaFixture extends GenericContainer<KafkaFixture> {
        KafkaFixture() {
            super("apache/kafka:3.7.1");withExposedPorts(19092);
            withEnv(Map.of("KAFKA_NODE_ID","1","KAFKA_PROCESS_ROLES","broker,controller","KAFKA_CONTROLLER_QUORUM_VOTERS","1@localhost:9093",
                    "KAFKA_LISTENERS","INTERNAL://0.0.0.0:9092,CONTROLLER://0.0.0.0:9093,HOST://0.0.0.0:19092",
                    "KAFKA_LISTENER_SECURITY_PROTOCOL_MAP","INTERNAL:PLAINTEXT,CONTROLLER:PLAINTEXT,HOST:PLAINTEXT",
                    "KAFKA_INTER_BROKER_LISTENER_NAME","INTERNAL","KAFKA_CONTROLLER_LISTENER_NAMES","CONTROLLER",
                    "KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR","1","KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS","0","KAFKA_AUTO_CREATE_TOPICS_ENABLE","false"));
            withCommand("/bin/bash","-c","while [ ! -f /tmp/seen-kafka-start ]; do sleep 0.1; done; . /tmp/seen-kafka-start; exec /etc/kafka/docker/run");
            waitingFor(Wait.forLogMessage(".*Kafka Server started.*",1).withStartupTimeout(Duration.ofSeconds(90)));
        }
        @Override protected void containerIsStarting(InspectContainerResponse info) {copyFileToContainer(Transferable.of("export KAFKA_ADVERTISED_LISTENERS='INTERNAL://localhost:9092,HOST://"+bootstrap()+"'\n",0644),"/tmp/seen-kafka-start");}
        String bootstrap(){return getHost()+":"+getMappedPort(19092);}
    }
}
