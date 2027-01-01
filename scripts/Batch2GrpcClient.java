package com.recsys.recengine.grpc;

import io.grpc.*;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import net.devh.boot.grpc.client.interceptor.GlobalClientInterceptorConfigurer;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 仅专项 19 演练启用。记录实际发出的内容查询，未发出、异常或缺父段均不能补采。 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "batch2.grpc-tracing", havingValue = "true")
public class Batch2GrpcClient {
    @Bean
    GlobalClientInterceptorConfigurer observedContentClient(Tracer tracer, Propagator propagator) {
        return interceptors -> interceptors.add(new ClientInterceptor() {
            @Override public <Q,R> ClientCall<Q,R> interceptCall(MethodDescriptor<Q,R> method,
                    CallOptions options, Channel next) {
                var call = next.newCall(method, options);
                if (!"BatchGetItems".equals(method.getBareMethodName())) return call;
                return new ForwardingClientCall.SimpleForwardingClientCall<>(call) {
                    @Override public void start(Listener<R> listener, Metadata headers) {
                        var span = tracer.spanBuilder().kind(Span.Kind.CLIENT).name("BatchGetItems")
                                .tag("rpc.system", "grpc").start();
                        propagator.inject(span.context(), headers,
                                (metadata,key,value) -> metadata.put(Metadata.Key.of(key, Metadata.ASCII_STRING_MARSHALLER),value));
                        try {
                            super.start(new ForwardingClientCallListener.SimpleForwardingClientCallListener<>(listener) {
                                @Override public void onClose(Status status, Metadata trailers) {
                                    if (!status.isOk()) span.error(status.asRuntimeException());
                                    span.end();
                                    super.onClose(status, trailers);
                                }
                            },headers);
                        } catch (RuntimeException failure) {
                            span.error(failure).end();
                            throw failure;
                        }
                    }
                };
            }
        });
    }
}
