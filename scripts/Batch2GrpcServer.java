package com.recsys.contentserving.grpc;

import io.grpc.*;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.propagation.Propagator;
import net.devh.boot.grpc.server.interceptor.GlobalServerInterceptorConfigurer;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 专项 19 的接收端独立取父段。只在真实服务回包时结束，状态不改写。 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "batch2.grpc-tracing", havingValue = "true")
public class Batch2GrpcServer {
    @Bean
    GlobalServerInterceptorConfigurer observedContentServer(Propagator propagator) {
        return interceptors -> interceptors.add(new ServerInterceptor() {
            @Override public <Q,R> ServerCall.Listener<Q> interceptCall(ServerCall<Q,R> call,
                    Metadata headers, ServerCallHandler<Q,R> next) {
                if (!"BatchGetItems".equals(call.getMethodDescriptor().getBareMethodName()))
                    return next.startCall(call, headers);
                var span = propagator.extract(headers, (metadata, key) ->
                        metadata.get(Metadata.Key.of(key, Metadata.ASCII_STRING_MARSHALLER)))
                        .kind(Span.Kind.SERVER).name("BatchGetItems").tag("rpc.system", "grpc").start();
                try {
                    return next.startCall(new ForwardingServerCall.SimpleForwardingServerCall<>(call) {
                        @Override public void close(Status status, Metadata trailers) {
                            if (!status.isOk()) span.error(status.asRuntimeException());
                            span.end();
                            super.close(status,trailers);
                        }
                    }, headers);
                } catch (RuntimeException failure) {
                    span.error(failure).end();
                    throw failure;
                }
            }
        });
    }
}
