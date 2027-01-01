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
