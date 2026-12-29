package com.recsys.streaming.reliable;

import com.recsys.common.personal.PersonalStreams;
import org.apache.flink.api.common.eventtime.WatermarkStrategy;
import org.apache.flink.api.common.restartstrategy.RestartStrategies;
import org.apache.flink.configuration.Configuration;
import org.apache.flink.connector.kafka.source.KafkaSource;
import org.apache.flink.streaming.api.CheckpointingMode;
import org.apache.flink.streaming.api.environment.CheckpointConfig;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import static com.recsys.streaming.reliable.FeatureSettings.value;

/** 会话实时任务只接受独立检查点和专用来源。恢复不会将历史事件时间改为收到时间。 */
public final class SessionProjectionJob {
    private SessionProjectionJob() {}
    /** 未给出范围、来源、检查点或连接时拒绝启动，不回到长期特征任务。 */
    public static void run(Map<String,String> args) throws Exception {
        String flag=value(args,"verified","RECSYS_PERSONAL_VERIFIED","false");
        if(!flag.equals("true") && !flag.equals("false")) throw new IllegalArgumentException("会话来源配置无效");
        var settings=new SessionProjection.Settings(value(args,"scope","RECSYS_INTEGRATION_SCOPE",null),
                PersonalStreams.traffic(Boolean.parseBoolean(flag)),value(args,"source-id","RT_SESSION_SOURCE",null),
                value(args,"redis-host","REDIS_HOST",null),Integer.parseInt(value(args,"redis-port","REDIS_PORT","6379")));
        String checkpoint=value(args,"checkpoint-dir","RT_SESSION_CHECKPOINT",null);
        String kafka=value(args,"kafka","KAFKA_SERVERS",null);
        String restore=value(args,"restore","RT_SESSION_RESTORE",null);
        build(StreamExecutionEnvironment.getExecutionEnvironment(),settings,kafka,checkpoint,restore).execute("recsys-personal-sessions-v1");
    }

    /** 全量快照按会话键和服务端代次收敛，外部写入以版本去重。 */
    public static StreamExecutionEnvironment build(StreamExecutionEnvironment env,SessionProjection.Settings settings,
            String kafka,String checkpoint,String restore) {
        if(kafka==null || kafka.isBlank() || checkpoint==null || !URI.create(checkpoint).isAbsolute()
                || restore!=null && !URI.create(restore).isAbsolute()) throw new IllegalArgumentException("会话任务需要独立来源及检查点");
        Configuration config=new Configuration();
        if(restore!=null) config.setString("execution.savepoint.path",restore);
        config.setBoolean("execution.savepoint.ignore-unclaimed-state",false);
        env.configure(config,SessionProjectionJob.class.getClassLoader());
        env.setParallelism(1);env.setMaxParallelism(1);
        env.enableCheckpointing(10_000,CheckpointingMode.EXACTLY_ONCE);
        env.getCheckpointConfig().setCheckpointStorage(checkpoint);
        env.getCheckpointConfig().setCheckpointTimeout(60_000);
        env.getCheckpointConfig().setMaxConcurrentCheckpoints(1);
        env.getCheckpointConfig().enableExternalizedCheckpoints(CheckpointConfig.ExternalizedCheckpointCleanup.RETAIN_ON_CANCELLATION);
        env.setRestartStrategy(RestartStrategies.fixedDelayRestart(3,Duration.ofSeconds(15)));
        String id=settings.topic()+"-"+settings.source();
        var source=KafkaSource.<String>builder().setBootstrapServers(kafka).setTopics(settings.topic())
                .setGroupId("recsys-"+id).setStartingOffsets(new ReliableFeatureJob.StrictEarliest())
                .setProperty("allow.auto.create.topics","false").setProperty("auto.offset.reset","none")
                .setProperty("enable.auto.commit","false").setDeserializer(new SessionProjection.Wire(settings)).build();
        env.fromSource(source,WatermarkStrategy.noWatermarks(),"personal-session-live").uid("source-"+id)
                .addSink(new SessionProjection(settings)).uid("projection-"+id).name("personal-session-snapshot");
        return env;
    }
}
