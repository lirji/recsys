package com.recsys.recengine.legacy;

import com.recsys.common.behavior.LegacyDelivery;
import com.recsys.platform.web.*;
import com.recsys.recengine.persistence.mapper.primary.LegacyDeliveryMapper.Claim;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Objects;
import java.util.function.Function;

/** 一次领取一个原始交付批次。超时、丢应答和进程退出后，继续投递原消息。 */
public final class LegacyDeliveryRelay {
    public enum State { EMPTY, PUBLISHED, RETRY, PAUSED, STALE }
    private final LegacyDeliveryStore store;
    private final Function<DeliveryEnvelope,LegacyDelivery.Ack> sender;

    public LegacyDeliveryRelay(LegacyDeliveryStore store,Function<DeliveryEnvelope,LegacyDelivery.Ack> sender) {
        this.store=store;this.sender=Objects.requireNonNull(sender);
    }

    /** 领取与确认均为独立原子 SQL。网络阶段严禁占用业务事务。 */
    public State relayOne() {
        if(TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("禁止在事务内发送");
        store.sql.pauseExpired(store.scope);
        Claim c=store.sql.claim(store.scope);
        if(c==null) return State.EMPTY;
        var envelope=new DeliveryEnvelope(c.payload(),c.digest());
        try {
            var b=envelope.verify(store.scope);
            if(!store.scope.equals(c.scope()) || !store.source.equals(b.sourceId())
                    || !b.deliveryId().equals(c.deliveryId()) || !b.eventId().equals(c.eventId())) return pause(c);
        } catch(RuntimeException damaged) { return pause(c); }

        LegacyDelivery.Ack reply;
        try { reply=sender.apply(envelope); }
        catch(RuntimeException failure) {
            if(failure instanceof PublicHttpException status && status.getStatusCode().is4xxClientError()) return pause(c);
            return finish(c,c.attempts()>=8?State.PAUSED:State.RETRY,"TRANSIENT");
        }
        var expected=new LegacyDelivery.Ack(c.scope(),c.deliveryId(),c.eventId(),c.digest());
        if(!expected.equals(reply)) return pause(c);
        return finish(c,State.PUBLISHED,null);
    }

    private State pause(Claim c) { return finish(c,State.PAUSED,"INVALID"); }
    private State finish(Claim c,State state,String reason) {
        return store.sql.finish(c,state==State.RETRY?"READY":state.name(),reason)==1?state:State.STALE;
    }

    /** 运维先核对原事件与失败原因，仅恢复同一暂停代，无法修改原消息。 */
    public boolean resume(java.util.UUID event,long fence) {
        return store.sql.resume(store.scope,event.toString(),fence)==1;
    }
}
