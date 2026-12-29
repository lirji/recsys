package com.recsys.ad.trade;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.common.serialization.*;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 单点故障不停止续办，发送只确认 Kafka 给出持久位置的原文。 */
class PilotWorkerTest {
    @Test void factsBindScopeAndBytesWithNoDefaultCluster() {
        var env=new MockEnvironment().withProperty("spring.kafka.bootstrap-servers","localhost:9092");
        assertThrows(IllegalStateException.class,()->PilotKafkaSink.from("scope",env));
        var producer=new MockProducer<String,byte[]>(true,new StringSerializer(),new ByteArraySerializer());
        try(var sink=new PilotKafkaSink("scope",producer)) {
            byte[] original={9,0,4};
            sink.send("event-1",original);
            var fact=producer.history().getFirst();
            assertEquals("event-1",fact.key());
            assertTrue(fact.topic().matches("pilot-ad-v1-[0-9a-f]{64}"));
            assertArrayEquals(original,fact.value());
            new PilotKafkaSink("other",producer).send("event-1",original);
            assertNotEquals(fact.topic(),producer.history().getLast().topic());
            producer.sendException=new IllegalStateException();
            assertThrows(IllegalStateException.class,()->sink.send("event-1",original));
        }
        assertTrue(producer.closed());
    }

    @Test void slowBrokerAndTemporaryFailureLeaveRecoveryRunnable() throws Exception {
        var settlement=mock(PilotSettlement.class);
        var funds=mock(FinanceCommandService.class);
        var conversions=mock(ConversionAttributionService.class);
        var metrics=new SimpleMeterRegistry();
        var calls=new AtomicInteger();
        var recovered=new CountDownLatch(1);
        var broker=new CountDownLatch(1);
        var closing=new CountDownLatch(1);
        PilotSettlement.Sink sink=(id,body)->{};
        when(settlement.deliver(3,sink)).thenAnswer(call->{broker.countDown();closing.await(5,TimeUnit.SECONDS);return 1;});
        when(funds.reconcile(0,24)).thenReturn(new FinanceCommandService.Closing(0,2,1));
        when(conversions.drain(32)).thenAnswer(call->{
            if(calls.incrementAndGet()==1) throw new IllegalStateException();
            recovered.countDown();
            return 1;
        });
        var worker=new PilotWorker(settlement,funds,conversions,metrics,sink);
        try {
            worker.start();
            worker.start();
            assertTrue(worker.isRunning());
            assertTrue(broker.await(3,TimeUnit.SECONDS));
            assertTrue(recovered.await(3,TimeUnit.SECONDS));
            assertEquals(1,metrics.get("recsys.ad.pilot.failed").tag("task","attribution").counter().count());
            verify(settlement,timeout(3000).atLeastOnce()).expire(32);
            verify(funds,timeout(3000).atLeastOnce()).drain(16);
            verify(funds,timeout(3000)).reconcile(0,24);
        } finally {
            closing.countDown();
            worker.stop();
        }
        assertFalse(worker.isRunning());
    }
}
