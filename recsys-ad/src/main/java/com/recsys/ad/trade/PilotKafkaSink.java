package com.recsys.ad.trade;

import com.recsys.common.ad.CatalogEventCodec;
import org.apache.kafka.clients.producer.*;
import org.apache.kafka.common.serialization.*;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/** 单独批准的隔离集群，禁止沿用正式广告事实主题和集群默认值。消费方仍按事件号幂等。 */
public final class PilotKafkaSink implements PilotSettlement.Sink,AutoCloseable {
    private final Producer<String,byte[]> producer;
    private final String topic;

    PilotKafkaSink(String scope,Producer<String,byte[]> producer) {
        this.producer=producer;
        // 整个范围取摘要，避免不同符号经 Kafka 指标规范化后撞名。
        topic="pilot-ad-v1-"+CatalogEventCodec.digest(scope.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    static PilotKafkaSink from(String scope,Environment env) {
        String key="recsys.ad.pilot.kafka";
        if(env.getProperty(key+".bootstrap-servers","").isBlank())
            throw new IllegalStateException("试点事实必须显式配置隔离集群");
        var kafka=Binder.get(env).bind(key,KafkaProperties.class).get();
        var p=new HashMap<String,Object>(kafka.buildProducerProperties(null));
        p.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG,kafka.getBootstrapServers());
        p.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG,StringSerializer.class);
        p.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG,ByteArraySerializer.class);
        p.put(ProducerConfig.ACKS_CONFIG,"all");
        p.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG,true);
        p.put(ProducerConfig.MAX_IN_FLIGHT_REQUESTS_PER_CONNECTION,1);
        p.put(ProducerConfig.RETRIES_CONFIG,3);
        p.put(ProducerConfig.LINGER_MS_CONFIG,0);
        p.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG,1500);
        p.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG,4000);
        p.put(ProducerConfig.MAX_BLOCK_MS_CONFIG,1000);
        p.put(ProducerConfig.MAX_REQUEST_SIZE_CONFIG,65536);
        p.put(ProducerConfig.BUFFER_MEMORY_CONFIG,1048576L);
        return new PilotKafkaSink(scope,new KafkaProducer<>(p));
    }

    /** 只传递已校验的原始字节，超时、中断和响应不确定时绝不标记成功。 */
    @Override public void send(String id,byte[] bytes) {
        try {
            var committed=producer.send(new ProducerRecord<>(topic,id,bytes)).get(5,TimeUnit.SECONDS);
            if(!topic.equals(committed.topic()) || !committed.hasOffset()) throw new IllegalStateException("未确认隔离事实");
        } catch(InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("试点发送已中断");
        } catch(ExecutionException | TimeoutException failed) {
            throw new IllegalStateException("试点发送待确认");
        }
    }

    /** 关闭连接不改变数据库中的发送义务。 */
    @Override public void close() {producer.close(Duration.ofSeconds(2));}
}
