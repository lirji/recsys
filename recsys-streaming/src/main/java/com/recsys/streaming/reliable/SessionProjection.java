package com.recsys.streaming.reliable;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.recsys.common.personal.PersonalSession;
import com.recsys.common.personal.PersonalStreams;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.configuration.Configuration;
import org.apache.flink.connector.kafka.source.reader.deserializer.KafkaRecordDeserializationSchema;
import org.apache.flink.streaming.api.functions.sink.RichSinkFunction;
import org.apache.flink.util.Collector;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import redis.clients.jedis.Jedis;

import java.io.IOException;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/** 本人会话专用 Flink 投影，不与长期活跃特征共用窗口、组或 Redis 键。 */
public final class SessionProjection extends RichSinkFunction<String> {
    public record Settings(String scope,String traffic,String source,String host,int port) implements Serializable {
        public Settings {
            PersonalStreams.topic(PersonalStreams.SESSION,traffic,scope);
            if(source==null || !source.matches("[0-9a-f]{64}") || host==null || host.isBlank()
                    || port<=0 || port>65535) throw invalid();
        }
        /** 物理主题完全由范围和授权类型派生，不能指向 HISTORY。 */
        public String topic() { return PersonalStreams.topic(PersonalStreams.SESSION,traffic,scope); }
    }
    private record Envelope(int schemaVersion,UUID eventId,String sourceId,String scope,String aggregateType,
                            UUID aggregateId,long version,long occurredAt,UUID causationId,PersonalSession.Snapshot payload) {
        @Override public String toString() { return "SessionEvent[v="+version+"]"; }
    }
    private static final ObjectMapper JSON=JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES,
                    DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .disable(com.fasterxml.jackson.databind.MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT).build();
    private final Settings settings;
    private transient Jedis redis;
    private transient String script;

    public SessionProjection(Settings settings) { this.settings=settings; }

    /** 错误来源或坏数据不能被悄悄确认，错误信息不回显行为正文。 */
    public static final class Wire implements KafkaRecordDeserializationSchema<String> {
        private final Settings settings;
        public Wire(Settings settings) { this.settings=settings; }
        @Override public TypeInformation<String> getProducedType() { return TypeInformation.of(String.class); }
        @Override public void deserialize(ConsumerRecord<byte[],byte[]> record,Collector<String> out) {
            if(!settings.topic().equals(record.topic()) || record.key()==null || record.value()==null
                    || record.key().length!=36 || record.value().length>32768) throw invalid();
            String raw=new String(record.value(),StandardCharsets.UTF_8);
            if(!Arrays.equals(record.value(),raw.getBytes(StandardCharsets.UTF_8))) throw invalid();
            var e=decode(settings,raw);
            if(!Arrays.equals(record.key(),e.aggregateId().toString().getBytes(StandardCharsets.UTF_8))) throw invalid();
            out.collect(raw);
        }
    }

    private static Envelope decode(Settings settings,String raw) {
        try {
            if(raw==null || raw.getBytes(StandardCharsets.UTF_8).length>32768) throw invalid();
            var e=JSON.readValue(raw,Envelope.class);
            var s=e.payload();
            if(e.schemaVersion()!=1 || e.eventId()==null || e.causationId()==null || !"SESSION".equals(e.aggregateType())
                    || !settings.scope().equals(e.scope()) || !settings.source().equals(e.sourceId())
                    || !settings.traffic().equals(s.traffic()) || !s.sessionRef().equals(e.aggregateId())
                    || e.version()!=s.generation() || e.occurredAt()<s.openedAt()
                    || s.active() && (e.occurredAt()>=s.expiresAt() || s.expiresAt()-e.occurredAt()>PersonalSession.IDLE_MS
                        || s.recent().stream().anyMatch(p->p.occurredMs()>e.occurredAt()))) throw invalid();
            return e;
        } catch(Exception malformed) { throw invalid(); }
    }

    /** 绝对过期和代次比较在同一 Lua 操作内执行，重放不刷新存活时间。 */
    @Override public void open(Configuration ignored) throws IOException {
        try(var resource=getClass().getResourceAsStream("/streaming/session-snapshot.lua")) {
            if(resource==null) throw invalid();
            script=new String(resource.readAllBytes(),StandardCharsets.UTF_8);
        }
        redis=new Jedis(settings.host(),settings.port(),1000,1000);
    }
    /** 事件顺序由会话代约束，旧代和字节相同的重投可安全跳过。 */
    public boolean apply(String raw) throws Exception {
        var snapshot=decode(settings,raw).payload();
        String key=PersonalSession.key(settings.scope(),settings.traffic(),snapshot.sessionRef());
        String json=JSON.writeValueAsString(snapshot);
        long status=((Number)redis.eval(script,List.of(key),List.of(Long.toString(snapshot.generation()),
                Long.toString(snapshot.expiresAt()),Long.toString(snapshot.hardExpiresAt()),
                snapshot.active()?"ACTIVE":"CLOSED",FeatureSettings.digest(json),json))).longValue();
        if(status<0) throw new IllegalStateException("会话版本或时钟冲突");
        return status>0;
    }
    /** 失败向上传递，让检查点按原坐标恢复。 */
    @Override public void invoke(String raw,Context context) throws Exception {
        boolean applied=apply(raw);
        getRuntimeContext().getMetricGroup().counter(applied?"session_applied":"session_ignored").inc();
    }
    /** 关闭本执行器专属连接。 */
    @Override public void close() { if(redis!=null) redis.close(); }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("会话事件或范围无效"); }
}
