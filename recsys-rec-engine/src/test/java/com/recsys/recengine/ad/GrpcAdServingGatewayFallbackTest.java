package com.recsys.recengine.ad;

import com.recsys.common.ad.SearchAdsResponse;
import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.common.query.StructuredQuery;
import com.recsys.proto.ad.v1.AdServingServiceGrpc;
import com.recsys.proto.ad.v1.AdsReply;
import com.recsys.proto.ad.v1.SearchAdsRequest;
import io.github.resilience4j.springboot3.circuitbreaker.autoconfigure.CircuitBreakerAutoConfiguration;
import io.github.resilience4j.springboot3.retry.autoconfigure.RetryAutoConfiguration;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Status;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P1 降级契约(钱链路代表):ad-serving gRPC 熔断/超时时的 fallback 语义——
 * 搜索广告降级为"无广告 feed"(自然结果照常),写结果未知不能再显示成功。
 * content/user 网关的 fallback 同构(空 hydrate / 冷启动),不逐一重复。
 */
class GrpcAdServingGatewayFallbackTest {

    private final GrpcAdServingGateway gateway = new GrpcAdServingGateway();

    @Test
    void searchAdsFallback_returnsNoAds() {
        SearchAdsResponse resp = gateway.searchAdsFallback(
                42L, null, 3, "home", "bucketA", 0.5, new RuntimeException("ad-serving down"));
        assertNotNull(resp);
        assertTrue(resp.ads().isEmpty(), "降级应返回空广告(no-ad feed)");
        assertTrue(resp.userId() == 42L, "userId 透传");
    }

    @Test
    void billingFallbacks_reportUnknownInsteadOfFalseSuccess() {
        assertEquals(ErrorCode.AD_WRITE_RESULT_UNKNOWN, assertThrows(PublicErrorException.class, () ->
                gateway.recordClickFallback("req-1", 100L, 42L, new RuntimeException("down"))).errorCode());
        assertEquals(ErrorCode.AD_WRITE_RESULT_UNKNOWN, assertThrows(PublicErrorException.class, () ->
                gateway.recordConversionFallback("req-1", 100L, 42L, new RuntimeException("down"))).errorCode());
        assertEquals(ErrorCode.AD_WRITE_RESULT_UNKNOWN, assertThrows(PublicErrorException.class, () ->
                gateway.recordOutcomeFallback("event", 1, 42, "purchase", 1, null, new RuntimeException("down"))).errorCode());
    }

    /** 请求独立计数，验证并发超时既不重发，也不把相同的搜索词合并成一次。 */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void concurrentDeadlinesOrOldServerNeverReplay(boolean oldServer) throws Exception {
        var attempts = new ConcurrentHashMap<Long, Integer>();
        var legacyCalls = new java.util.concurrent.atomic.AtomicInteger();
        class LegacyServer extends AdServingServiceGrpc.AdServingServiceImplBase {
            @Override public void searchAds(SearchAdsRequest request, StreamObserver<AdsReply> observer) {
                legacyCalls.incrementAndGet();
                observer.onError(Status.UNAVAILABLE.asRuntimeException());
            }
        }
        var service = oldServer ? new LegacyServer() : new LegacyServer() {
            @Override public void searchCandidates(SearchAdsRequest request, StreamObserver<AdsReply> observer) {
                attempts.merge(request.getUserId(), 1, Integer::sum);
                observer.onError(Status.DEADLINE_EXCEEDED.asRuntimeException());
            }
        };
        var server = NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0)).addService(service).build().start();
        var channel = ManagedChannelBuilder.forAddress("127.0.0.1", server.getPort()).usePlaintext().build();
        try (var pool = Executors.newFixedThreadPool(6)) {
            ReflectionTestUtils.setField(gateway, "stub", AdServingServiceGrpc.newBlockingStub(channel)
                    .withDeadlineAfter(30, TimeUnit.SECONDS));
            new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(AopAutoConfiguration.class,
                    CircuitBreakerAutoConfiguration.class, RetryAutoConfiguration.class))
                    .withBean(GrpcAdServingGateway.class, () -> gateway)
                    .withPropertyValues("recsys.ad.serving.mode=grpc", "spring.aop.proxy-target-class=true",
                            "resilience4j.retry.instances.ad-serving-grpc.max-attempts=2",
                            "resilience4j.retry.instances.ad-serving-grpc.retry-exception-predicate=com.recsys.proto.grpc.GrpcRetryablePredicate")
                    .run(context -> {
                        var client = context.getBean(GrpcAdServingGateway.class);
                        var query = new StructuredQuery("q", "q", null, null, null, null);
                        var replies = new ArrayList<Future<SearchAdsResponse>>();
                        for (long user = 1; user <= 6; user++) {
                            long id = user;
                            replies.add(pool.submit(() -> client.searchAds(id, query, 1, "search", "default", .1)));
                        }
                        for (var reply : replies) {
                            var result = reply.get(30, TimeUnit.SECONDS);
                            assertTrue(result.ads().isEmpty());
                            if (!oldServer) assertEquals(1, attempts.get(result.userId()));
                        }
                        assertEquals(oldServer ? 0 : 6, attempts.size());
                        assertEquals(0, legacyCalls.get());
                    });
        } finally {
            channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
            server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }
}
