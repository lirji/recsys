package com.recsys.behavior.personal;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.behavior.persistence.mapper.primary.PersonalOutboxMapper;
import com.recsys.behavior.persistence.mapper.primary.PersonalOutboxMapper.*;
import com.recsys.common.personal.PersonalStreams;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.concurrent.TimeUnit;

/** 发送自然可见与会话增量。领取、事务外发送和确认分开，接收者须按原事件号去重。 */
public final class PersonalEventRelay {
    public enum Result { EMPTY, PUBLISHED, RETRY, PAUSED, STALE, STOPPING }
    private static final ObjectMapper JSON=new ObjectMapper();
    private final PersonalOutboxMapper sql;
    private final Lane lane;
    private final Producer<String,String> producer;

    public PersonalEventRelay(PersonalOutboxMapper sql,Lane lane,Producer<String,String> producer) {
        PersonalStreams.topic(PersonalStreams.VISIBLE,lane.traffic(),lane.scope());
        this.sql=sql;
        this.lane=lane;
        this.producer=producer;
    }

    /** 每次最多发送一条。超时只代表结果未知，绝不另分配逻辑事件号。 */
    public Result relayOne() {
        if(TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("发送必须在事务外");
        if(Thread.currentThread().isInterrupted()) return Result.STOPPING;
        sql.exhaust(lane);
        var row=sql.claim(lane);
        if(row==null) return Result.EMPTY;
        if(!valid(row)) return complete(row,Result.PAUSED);
        String topic=PersonalStreams.topic("VISIBLE".equals(row.kind())?PersonalStreams.VISIBLE:PersonalStreams.SESSION,
                row.traffic(),row.scope());
        try {
            producer.send(new ProducerRecord<>(topic,row.aggregateId(),row.payload())).get(6,TimeUnit.SECONDS);
        } catch(InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return Result.STOPPING;
        } catch(Exception unknown) {
            return complete(row,row.attempts()<8?Result.RETRY:Result.PAUSED);
        }
        // 经纪人已确认后更新失败仍由原租约接管，不能改写为首次发送失败。
        return complete(row,Result.PUBLISHED);
    }

    private Result complete(Claim row,Result status) {
        return sql.finish(row,status==Result.RETRY?"READY":status.name())==1?status:Result.STALE;
    }

    private boolean valid(Claim row) {
        try {
            if(!lane.scope().equals(row.scope()) || !lane.traffic().equals(row.traffic())
                    || !VerifiedReceiptService.sha(row.payload()).equals(row.digest())) return false;
            var event=JSON.readTree(row.payload());
            return event.path("schemaVersion").asInt()==1 && event.path("version").asLong()>=1
                    && row.eventId().equals(event.path("eventId").textValue())
                    && row.aggregateId().equals(event.path("aggregateId").textValue())
                    && row.scope().equals(event.path("scope").textValue())
                    && row.kind().equals(event.path("aggregateType").textValue())
                    && row.traffic().equals(event.path("payload").path("traffic").textValue());
        } catch(Exception invalid) { return false; }
    }
}
