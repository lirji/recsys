package com.recsys.ad.trade;

import com.recsys.common.ad.CatalogEventCodec;
import com.recsys.common.ad.pilot.CampaignBook.Charge;
import com.recsys.common.ad.pilot.PilotDelivery.Kind;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.*;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.*;
import org.springframework.mock.env.MockEnvironment;
import org.testcontainers.containers.PostgreSQLContainer;

import static org.junit.jupiter.api.Assertions.*;

/** 复用资金回归的临时 Kafka/PG，真实确认后模拟数据库未收到响应。 */
public final class PilotBrokerProbe {
    private PilotBrokerProbe() {}

    /** 一次点击、三份事实。两个生产者先后发出六条记录，键和原文严格相同。 */
    public static void replay(PostgreSQLContainer<?> pg,String bootstrap) throws Exception {
        DeliveryLab.install(pg);
        var lab=new DeliveryLab(pg,Charge.CPC,false,3);
        var view=lab.issue(UUID.randomUUID());
        lab.f.time.addAndGet(1200);
        assertTrue(lab.receive(view,Kind.VISIBLE).accepted());
        assertTrue(lab.receive(view,Kind.CLICK).accepted());
        String name="pilot-ad-v1-"+CatalogEventCodec.digest(lab.f.scope.getBytes(StandardCharsets.UTF_8));
        var property=new MockEnvironment().withProperty("recsys.ad.pilot.kafka.bootstrap-servers",bootstrap);
        try(var broker=Admin.create(Map.of("bootstrap.servers",bootstrap))) {
            broker.createTopics(List.of(new NewTopic(name,1,(short)1))).all().get(15,TimeUnit.SECONDS);
            // 探测单独创建的试点分区，不发送预热消息，保留六条真实投递的计数。
            var partition=new TopicPartition(name,0);
            var end=broker.listOffsets(Map.of(partition,OffsetSpec.latest())).partitionResult(partition);
            assertEquals(0L,end.get(15,TimeUnit.SECONDS).offset());
        }
        Map<String,byte[]> sent=new HashMap<>();
        try(var first=PilotKafkaSink.from(lab.f.scope,property)) {
            assertEquals(0,lab.settlement.deliver(3,(id,body)->{
                first.send(id,body);
                sent.put(id,body);
                throw new IllegalStateException("ACK lost");
            }));
        }
        assertEquals(3,sent.size());
        lab.f.time.addAndGet(30001);
        try(var next=PilotKafkaSink.from(lab.f.scope,property)) {
            assertEquals(3,lab.settlement.deliver(3,next));
            assertEquals(0,lab.settlement.deliver(3,next));
        }
        try(var consumer=new KafkaConsumer<String,byte[]>(Map.of("bootstrap.servers",bootstrap,
                "enable.auto.commit","false","allow.auto.create.topics","false"),
                new StringDeserializer(),new ByteArrayDeserializer())) {
            var partition=new TopicPartition(name,0);
            consumer.assign(List.of(partition));
            consumer.seek(partition,0);
            assertEquals(6L,consumer.endOffsets(List.of(partition),Duration.ofSeconds(10)).get(partition));
            var counts=new HashMap<String,Integer>();
            // 在独立测试接收表按事件号受理，不能仅证明生产者重发了两次。
            lab.f.jdbc.execute("CREATE TABLE pilot_sink(event_id text PRIMARY KEY,kind text,amount bigint)");

            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(15);
            while(consumer.position(partition)<6 && System.nanoTime()<deadline) {
                for(var row:consumer.poll(Duration.ofMillis(500))) {
                    assertArrayEquals(sent.get(row.key()),row.value());
                    counts.merge(row.key(),1,Integer::sum);
                    var fact=PilotStore.JSON.readValue(row.value(),PilotSettlement.Fact.class);
                    assertEquals(row.key(),fact.eventId());
                    lab.f.jdbc.update("INSERT INTO pilot_sink VALUES(?,?,?) ON CONFLICT DO NOTHING",
                            row.key(),fact.kind(),fact.amountMicros());
                }
            }
            assertEquals(sent.keySet(),counts.keySet());
            assertTrue(counts.values().stream().allMatch(n->n==2));
        }
        assertEquals(3,lab.f.jdbc.queryForObject("SELECT count(*) FROM pilot_sink",Integer.class));
        assertEquals(2000000L,lab.f.jdbc.queryForObject("SELECT sum(amount) FROM pilot_sink WHERE kind='CHARGE'",Long.class));
        System.out.printf("S1-Kafka op=%s ref=%s eventIds=%s messages=6 accepted=3 chargedMicros=2000000%n",
                view.operationId(),view.qualificationRef(),sent.keySet());
        assertEquals(2,lab.count("finance_v1.journal"));
        assertEquals("98.000000",lab.f.balance().posted());
    }
}
