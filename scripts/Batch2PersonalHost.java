package com.recsys.platform.batch2;

import io.grpc.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.recengine.filter.seen.*;
import com.recsys.recengine.filter.ReplicaSeenItemsSource;
import com.recsys.recengine.user.GrpcUserProfileReader;
import com.recsys.recengine.content.GrpcContentGateway;
import org.apache.kafka.clients.admin.*;
import org.apache.kafka.common.TopicPartition;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.*;
import org.springframework.context.ApplicationContext;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** 只放入隔离引擎的测试装配。启动前登记独占组，文件信号仅允许停、启本批监听器。 */
@Configuration(proxyBeanMethods=false)
@ConditionalOnClass(name="com.recsys.recengine.RecEngineApplication")
public class Batch2PersonalHost {
    static final ObjectMapper JSON = new ObjectMapper();

    /** 仅联合恢复独占进程使用此入口。 */
    public static void main(String[] args) throws Exception {
        if(args.length!=2 || !args[0].equals("recovery"))throw new IllegalArgumentException();
        NaturalRecovery.main(args);
    }

    @Bean ApplicationRunner observePersonal(ApplicationContext context) {
        return args -> {
            var path=Path.of(System.getenv("RX_CONTROL"));
            var binding=List.of(org.springframework.aop.support.AopUtils.getTargetClass(context.getBean(ReplicaSeenItemsSource.class)).getSimpleName(),
                    org.springframework.aop.support.AopUtils.getTargetClass(context.getBean(GrpcUserProfileReader.class)).getSimpleName(),
                    org.springframework.aop.support.AopUtils.getTargetClass(context.getBean(GrpcContentGateway.class)).getSimpleName());
            var admin=Admin.create(Map.of("bootstrap.servers",System.getenv("KAFKA_SERVERS"),
                    "default.api.timeout.ms","5000","request.timeout.ms","5000"));
            var topic=System.getenv("SEEN_LIVE_TOPIC");
            var group=System.getenv("SEEN_LIVE_GROUP");
            var partition=new TopicPartition(topic,0);
            var repository=context.getBean(SeenRecoveryRepository.class);
            var service=context.getBean("liveSeenRecoveryService",SeenRecoveryService.class);
            var listener=context.getBean("liveSeenListenerControl",SeenListenerControl.class);
            if(repository.control("LIVE")==null) {
                var id=UUID.randomUUID();
                service.initialize(id,SeenOffsetInitializer.Mode.EARLIEST_RETAINED,"owner","本人隔离专项");
                if(!"SUCCEEDED".equals(service.advance(id).status()))throw new IllegalStateException("起点登记失败");
            }
            var desc=admin.describeTopics(List.of(topic)).allTopicNames().get(10,TimeUnit.SECONDS).get(topic);
            var beginning=admin.listOffsets(Map.of(partition,OffsetSpec.earliest())).all().get().get(partition).offset();
            listener.start();
            var thread = new Thread(() -> {
                try(admin) {
                    while(!Thread.currentThread().isInterrupted()) {
                        boolean pause=Files.exists(path.resolve("pause"));
                        if(pause && listener.isRunning())listener.stop();
                        if(!pause && !listener.isRunning())listener.start();
                        var offsets=admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata().get(5,TimeUnit.SECONDS);
                        var next=admin.listOffsets(Map.of(partition,OffsetSpec.latest())).all().get().get(partition).offset();
                        var marker=path.resolve("seen.tmp");
                        JSON.writeValue(marker.toFile(),Map.of("binding",binding,"topic",topic,"topicId",desc.topicId().toString(),
                                "leader",desc.partitions().getFirst().leader().id(),"begin",beginning,"group",group,
                                "committed",offsets.get(partition).offset(),"end",next,"active",listener.isRunning(),
                                "assigned",listener.assigned()!=null && listener.assigned().contains(partition)));
                        Files.move(marker,path.resolve("seen.json"),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
                        Thread.sleep(150);
                    }
                } catch(Exception failure) {throw new IllegalStateException(failure);}
            },"isolated-seen-observer");
            thread.setDaemon(true);
            thread.start();
        };
    }
}

/** 两端记录相同的合成响应摘要，忽略身份、内部令牌和其他 RPC 正文。 */
final class PersonalProbe {
    static synchronized void observe(Object value) {
        try {
            var result=new TreeMap<String,Object>();
            if (value instanceof com.recsys.proto.user.v1.Interests profile) {
                result.put("method","GetInterests");
                result.put("categories",profile.getCategoriesList());
            } else if(value instanceof com.recsys.proto.content.v1.BatchGetItemsReply batch) {
                result.put("method","BatchGetItems");
                result.put("items",batch.getItemsList().stream().map(i -> i.getItemId()).toList());
            } else return;
            byte[] raw=((com.google.protobuf.MessageLite)value).toByteArray();
            result.put("sha",HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(raw)));
            System.out.println("PERSONAL_RPC "+new ObjectMapper().writeValueAsString(result));
        } catch(Exception error) {throw new IllegalStateException(error);}
    }
}

@Configuration(proxyBeanMethods=false)
@ConditionalOnClass(name="net.devh.boot.grpc.client.interceptor.GlobalClientInterceptorConfigurer")
class PersonalClient {
    @Bean net.devh.boot.grpc.client.interceptor.GlobalClientInterceptorConfigurer clientProbe() {
        return all -> all.add(new ClientInterceptor() {
            public <I,O> ClientCall<I,O> interceptCall(MethodDescriptor<I,O> method, CallOptions options,Channel channel) {
                return new ForwardingClientCall.SimpleForwardingClientCall<>(channel.newCall(method,options)) {
                    @Override public void start(Listener<O> listener, Metadata metadata) {
                        super.start(new ForwardingClientCallListener.SimpleForwardingClientCallListener<>(listener) {
                            @Override public void onMessage(O message) {
                                PersonalProbe.observe(message);super.onMessage(message);
                            }
                        },metadata);
                    }
                };
            }
        });
    }
}

@Configuration(proxyBeanMethods=false)
@ConditionalOnClass(name="net.devh.boot.grpc.server.interceptor.GlobalServerInterceptorConfigurer")
class PersonalServer {
    @Bean net.devh.boot.grpc.server.interceptor.GlobalServerInterceptorConfigurer serverProbe() {
        return all -> all.add(new ServerInterceptor() {
            public <I,O> ServerCall.Listener<I> interceptCall(ServerCall<I,O> call, Metadata headers,
                                                            ServerCallHandler<I,O> next) {
                return next.startCall(new ForwardingServerCall.SimpleForwardingServerCall<>(call) {
                    @Override public void sendMessage(O message) {
                        PersonalProbe.observe(message); super.sendMessage(message);
                    }
                },headers);
            }
        });
    }
}

/** 13 仅在受限 PG 恢复已签发的合成交付。没有实验及排序写者，任何新签发都必须失败。 */
final class NaturalRecovery {
    static final ObjectMapper JSON=new ObjectMapper();

    static String nullable(com.fasterxml.jackson.databind.JsonNode row,String field){
        return row.path(field).isTextual()?row.path(field).asText():null;
    }

    /** 复用正式 store、授权和回执服务。内容只从本次真实交付中的展示字段恢复并复查摘要。 */
    static Map<String,Object> inspect(com.fasterxml.jackson.databind.JsonNode request,
                                      com.fasterxml.jackson.databind.JsonNode source) throws Exception {
        var pg=request.path("pg");
        int port=pg.path("PGPORT").asInt();
        if(!"127.0.0.1".equals(pg.path("PGHOST").asText()) || port<=1024 || port>65535 || port==5432 ||
                !"natural".equals(pg.path("PGDATABASE").asText()) || !"writer_natural".equals(pg.path("PGUSER").asText())
                || pg.path("PGPASSWORD").asText("").isEmpty())throw new IllegalArgumentException("恢复库未绑定本域私有地址");
        var ds=new org.springframework.jdbc.datasource.DriverManagerDataSource(
                "jdbc:postgresql://127.0.0.1:"+port+"/natural",
                pg.path("PGUSER").asText(),pg.path("PGPASSWORD").asText());
        var sessions=new org.mybatis.spring.SqlSessionTemplate(
                com.recsys.persistence.spring.SpringSqlSessions.create(ds,"classpath*:mapper/*/primary/**/*.xml"));
        var pref=new com.recsys.user.PreferenceService(
                sessions.getMapper(com.recsys.user.persistence.mapper.PreferenceMapper.class),ds,"local48",false);
        var who=new com.recsys.common.personal.PersonalIdentity("local48",source.path("subject").asText(),
                source.path("source").asText(),com.recsys.common.personal.PersonalIdentity.NO_DEVICE);
        var catalog=new HashMap<Long,com.recsys.content.Item>();
        for(var card:source.path("view").path("items")){
            long id=card.path("itemId").asLong();
            catalog.put(id,new com.recsys.content.Item(id,nullable(card,"title"),nullable(card,"category"),
                    List.of(),nullable(card,"description"),0));
        }
        var store=Class.forName("com.recsys.recengine.personal.PersonalDeliveryStore")
                .getDeclaredConstructor(org.mybatis.spring.SqlSessionTemplate.class);
        store.setAccessible(true);
        com.recsys.recengine.content.ContentGateway content=ids->{
            var selected=new HashMap<Long,com.recsys.content.Item>();
            for(long id:ids)if(catalog.containsKey(id))selected.put(id,catalog.get(id));
            return selected;
        };
        var delivery=(com.recsys.recengine.personal.VerifiedNaturalDeliveryService)
                com.recsys.recengine.personal.VerifiedNaturalDeliveryService.class.getConstructors()[0]
                        .newInstance(store.newInstance(sessions),pref,null,null,content,false,false);
        var receipts=new com.recsys.behavior.personal.VerifiedReceiptService(delivery::proof,null,sessions,false,false,false);
        var command=UUID.fromString(source.path("click").asText());
        var operation=UUID.fromString(source.path("view").path("operationId").asText());
        String stage=request.path("stage").asText();
        var report=new TreeMap<String,Object>();
        if(source.path("extended").asBoolean()){
            // 合成设备仅用于服务层关闭及复删，不冒充登录声明或浏览器签发。
            var device=new com.recsys.common.personal.PersonalIdentity(who.scope(),who.subject(),who.source(),
                    source.path("device").asText());
            var auth=new com.recsys.platform.security.AuthProperties();
            auth.setInternalSecret(UUID.randomUUID().toString());
            delivery.configureSessions(new com.recsys.recengine.personal.SessionInterestClient(auth,
                    java.net.URI.create("http://127.0.0.1:1")),false);
            var service=new com.recsys.behavior.personal.SessionEventService(delivery::permit,sessions,null,"local48",true,false);
            if(stage.equals("seed")){
                var open=service.control(device,UUID.fromString(source.path("open").asText()),
                        com.recsys.common.personal.PersonalSession.Action.OPEN,null);
                report.put("session",open.sessionRef());
            }else if(stage.equals("delta") || stage.equals("replay")){
                var ref=new org.springframework.jdbc.core.JdbcTemplate(ds).queryForObject(
                        "SELECT session_ref FROM personal_receipt_v1.session_owner",UUID.class);
                var close=service.control(device,UUID.fromString(source.path("close").asText()),
                        com.recsys.common.personal.PersonalSession.Action.CLOSE,ref);
                if(!close.state().equals("CLOSED"))throw new IllegalStateException("会话未关闭");
                report.put("closedMs",System.currentTimeMillis());
            }
        }
        if(stage.equals("seed")){
            var old=delivery.read(who,operation);
            var original=receipts.find(who,command);
            var slot=old.items().getFirst();
            var repeat=receipts.submit(who,new com.recsys.behavior.personal.VerifiedReceiptService.Command(command,
                    com.recsys.behavior.personal.VerifiedReceiptService.Kind.CLICK,UUID.fromString(slot.receiptRef()==null?
                    source.path("view").path("items").get(0).path("receiptRef").asText():slot.receiptRef()),
                    UUID.fromString(slot.exposureId()),old.policyVersion(),null));
            if(!original.equals(repeat) || !original.qualified())throw new IllegalStateException("原号回执不符");
            report.put("receipt",original.receiptId());
            report.put("delivery",old.deliveryId());
        }else{
            for(String kind:List.of("delivery","receipt")){
                try{
                    if(kind.equals("delivery"))delivery.read(who,operation);
                    else receipts.find(who,command);
                    throw new IllegalStateException("撤权仍可读取");
                }catch(com.recsys.common.error.PublicErrorException denied){
                    if(denied.errorCode()!=com.recsys.common.error.ErrorCode.FORBIDDEN)throw denied;
                    report.put(kind,denied.errorCode().name());
                }
            }
        }
        return report;
    }

    /** 凭据按阶段只经父进程匿名输入管道传入。 */
    public static void main(String[] args) throws Exception {
        var source=JSON.readTree(Path.of(args[1]).resolve("natural-source.json").toFile());
        var input=new java.io.BufferedReader(new java.io.InputStreamReader(System.in));
        for(String line;(line=input.readLine())!=null;)
            System.out.println("RX13 "+JSON.writeValueAsString(inspect(JSON.readTree(line),source)));
    }
}
