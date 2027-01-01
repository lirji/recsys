package com.recsys.adserving.grpc;

import com.recsys.ad.*;
import com.recsys.ad.persistence.mapper.addb.AdEventMapper;
import com.recsys.ad.persistence.mapper.sharded.AdCatalogMapper;
import com.recsys.common.ad.*;
import com.recsys.common.constant.RedisKeys;
import com.recsys.common.dto.RecommendItem;
import com.recsys.common.dto.RecommendResponse;
import com.recsys.common.query.StructuredQuery;
import com.recsys.persistence.spring.SpringSqlSessions;
import com.recsys.proto.ad.v1.AdServingServiceGrpc;
import com.recsys.proto.ad.v1.AdsReply;
import com.recsys.proto.ad.v1.SearchAdsRequest;
import com.recsys.rank.RankRouter;
import com.recsys.recengine.*;
import com.recsys.recengine.ad.GrpcAdServingGateway;
import com.recsys.recengine.experiment.ExperimentService;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.springboot3.circuitbreaker.autoconfigure.CircuitBreakerAutoConfiguration;
import io.github.resilience4j.springboot3.retry.autoconfigure.RetryAutoConfiguration;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Status;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.*;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.aop.support.AopUtils;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;

import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 旧搜索没有客户端操作号。真实回环在写入前或写入后拒绝首次响应，暴露应用层重发。 */
@Testcontainers
@Tag("money-chain")
class LegacySearchLoopbackTest {
    @Container static final PostgreSQLContainer<?> DB = new PostgreSQLContainer<>("postgres:16-alpine");
    @Container static final GenericContainer<?> CACHE = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
    private static final StructuredQuery QUERY = new StructuredQuery("dawn station", "dawn station", null, null, null, null);
    private final AdProperties props = new AdProperties();
    private final AtomicInteger calls = new AtomicInteger();
    private JdbcTemplate jdbc;
    private LettuceConnectionFactory connection;
    private StringRedisTemplate redis;
    private AdEventLogger logger;

    @BeforeEach void setup() throws Exception {
        var ds = new DriverManagerDataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword());
        jdbc = new JdbcTemplate(ds);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS ad_event(request_id text, query text, user_id bigint,
                  ad_id bigint, bidword_id bigint, position int, event_type text, pctr float8,
                  pctr_calib float8, ecpm float8, charged_price numeric, relevance float8,
                  ad_bucket text, creative_id bigint);
                TRUNCATE ad_event
                """);
        connection = new LettuceConnectionFactory(CACHE.getHost(), CACHE.getMappedPort(6379));
        connection.afterPropertiesSet();
        redis = new StringRedisTemplate(connection);
        redis.delete(redis.keys("ad:budget:*"));
        var sql = new SqlSessionTemplate(SpringSqlSessions.create(ds, "classpath*:mapper/ad/addb/AdEventMapper.xml"));
        logger = new AdEventLogger(sql.getMapper(AdEventMapper.class), mock(AdCatalogMapper.class), redis);
    }

    @AfterEach void close() {
        if (logger != null) ReflectionTestUtils.invokeMethod(logger, "shutdown");
        if (connection != null) connection.destroy();
    }

    /** 合成目录的第二条广告和第一个精确词，固定单次报价为 70 分。 */
    private AdPipeline pipeline() throws Exception {
        String input = System.getProperty("ad1.business");
        if (input != null) {
            assertTrue(Files.readAllLines(Path.of(input, "ad.csv")).get(2).startsWith(
                    "75000002,74000001,73000002,Dawn Station (2012),https://example.invalid/2,0.85,active,approved,,CPM,"));
            assertEquals("20,75000002,dawn station,EXACT,1.5,CPM",
                    Files.readAllLines(Path.of(input, "bidword.csv")).get(4));
        }
        var candidate = new AdCandidate(75000002, 73000002, 74000001, 20, 1.5, AdChannel.KW_EXACT, 1.5, .85);
        var ad = new SponsoredAd(candidate.adId(), candidate.itemId(), candidate.advertiserId(), candidate.bidwordId(),
                "Dawn Station (2012)", candidate.channel(), candidate.bid(), candidate.quality(), 1, 1, 1, 1, .70, 1, 0, "CPM");
        var recall = mock(AdRecallService.class);
        var relevance = mock(RelevanceGate.class);
        var audience = mock(AudienceTargeting.class);
        var pacing = spy(new PacingService(mock(AdCatalogMapper.class), redis, props));
        var bidding = mock(BiddingService.class);
        var assignment = mock(UpliftAssignmentService.class);
        when(recall.recall(any())).thenReturn(List.of(candidate));
        when(relevance.filter(any())).thenReturn(List.of(candidate));
        doReturn(List.of(candidate)).when(pacing).filterBudget(any());
        when(audience.filter(anyLong(), any())).thenReturn(List.of(candidate));
        when(bidding.auction(any(), any(), any(), any(), any(), any(), any(), anyInt(), anyDouble(), any()))
                .thenReturn(List.of(ad));
        when(assignment.collect(any(), anyLong(), any(), any(), any(), any(), any()))
                .thenReturn(new UpliftAssignmentService.Result(List.of(ad), false, false));
        return new AdPipeline(recall, relevance, pacing, bidding, logger, mock(AdCatalogReader.class),
                mock(RankRouter.class), props, new SimpleMeterRegistry(), mock(AntiFraudService.class),
                mock(AdEmbeddingSimilarity.class), mock(CreativeSelector.class), audience, mock(GuaranteedDeliveryService.class),
                mock(DfmCvrService.class), mock(UpliftService.class), assignment, mock(AdOutcomeService.class));
    }

    private int spent() {
        return redis.keys("ad:budget:74000001:*").stream().mapToInt(k -> Integer.parseInt(redis.opsForValue().get(k))).sum();
    }

    enum Fault { BEFORE, AFTER, NONE }

    private void run(Fault fault) throws Exception {
        assertEquals(0, spent());
        var service = new AdServingGrpcService(pipeline(), null) {
            @Override public void searchAds(SearchAdsRequest request, StreamObserver<AdsReply> downstream) {
                int attempt = calls.incrementAndGet();
                if (attempt == 1 && fault == Fault.BEFORE) {
                    downstream.onError(Status.UNAVAILABLE.asRuntimeException());
                    return;
                }
                super.searchAds(request, new StreamObserver<>() {
                    @Override public void onNext(AdsReply reply) {
                        // 曝光是异步落库，必须等真正提交和 Redis 归因完成才注入断响应。
                        await().atMost(Duration.ofSeconds(5)).until(() ->
                                redis.hasKey(RedisKeys.adExposure(reply.getRequestId(), 75000002))
                                && jdbc.queryForObject("SELECT count(*) FROM ad_event WHERE request_id=?",
                                Integer.class, reply.getRequestId()) == 1);
                        if (attempt == 1 && fault == Fault.AFTER) {
                            downstream.onError(Status.UNAVAILABLE.asRuntimeException());
                        } else {
                            downstream.onNext(reply);
                            downstream.onCompleted();
                        }
                    }
                    @Override public void onError(Throwable t) { downstream.onError(t); }
                    @Override public void onCompleted() {}
                });
            }
        };
        var server = NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0)).addService(service).build().start();
        var channel = ManagedChannelBuilder.forAddress("127.0.0.1", server.getPort()).usePlaintext().build();
        try {
            var target = new GrpcAdServingGateway();
            ReflectionTestUtils.setField(target, "stub", AdServingServiceGrpc.newBlockingStub(channel).withDeadlineAfter(30, TimeUnit.SECONDS));
            new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(AopAutoConfiguration.class,
                    CircuitBreakerAutoConfiguration.class, RetryAutoConfiguration.class))
                    .withBean(GrpcAdServingGateway.class, () -> target)
                    .withPropertyValues("recsys.ad.serving.mode=grpc", "spring.aop.proxy-target-class=true",
                            "resilience4j.retry.instances.ad-serving-grpc.max-attempts=2",
                            "resilience4j.retry.instances.ad-serving-grpc.wait-duration=10ms",
                            "resilience4j.retry.instances.ad-serving-grpc.retry-exception-predicate=com.recsys.proto.grpc.GrpcRetryablePredicate")
                    .run(context -> {
                        var gateway = context.getBean(GrpcAdServingGateway.class);
                        assertTrue(AopUtils.isAopProxy(gateway));
                        var breaker = context.getBean(CircuitBreakerRegistry.class).circuitBreaker("ad-serving-grpc");
                        if (fault == Fault.NONE) {
                            assertEquals(1, gateway.searchAds(42, QUERY, 1, "search", "default", .1).ads().size());
                        } else {
                            var feed = feed(gateway);
                            System.out.printf("%s attempts=%d records=%s spentCents=%d deliveredRequest=%s%n",
                                    fault, calls.get(), jdbc.queryForList("SELECT request_id,ad_id,charged_price FROM ad_event"),
                                    spent(), feed.requestId());
                            assertEquals(1, calls.get());
                            assertEquals("", feed.requestId());
                            assertEquals(1, feed.entries().size());
                            assertEquals(73000001, feed.entries().getFirst().itemId());
                            assertFalse(feed.entries().getFirst().ad());
                            assertEquals(1, breaker.getMetrics().getNumberOfFailedCalls());
                        }
                        breaker.transitionToOpenState();
                        assertTrue(gateway.searchAds(42, QUERY, 1, "search", "default", .1).ads().isEmpty());
                        assertEquals(1, calls.get());
                        int committed = fault == Fault.BEFORE ? 0 : 1;
                        assertEquals(committed, jdbc.queryForObject("SELECT count(*) FROM ad_event", Integer.class));
                        assertEquals(70 * committed, spent());
                    });
        } finally {
            channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
            server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    private BlendedFeedResponse feed(GrpcAdServingGateway gateway) {
        var natural = mock(RecommendOrchestrator.class);
        when(natural.recommend(any())).thenReturn(new RecommendResponse(42, "search",
                List.of(new RecommendItem(73000001, 1, List.of(), "organic")), "trace"));
        var search = new SearchAdsOrchestrator((raw, user) -> QUERY, mock(ExperimentService.class), gateway, props, mock(TraceIds.class));
        var feed = new FeedOrchestrator(natural, search, new AdMixer(props), new FrequencyCapService(redis, props), props);
        try {
            return feed.feed(42, QUERY.raw(), 10, "search");
        } finally {
            ReflectionTestUtils.invokeMethod(feed, "shutdown");
        }
    }

    @Test void committedResponseLost() throws Exception { run(Fault.AFTER); }
    @Test void failedBeforeProcessing() throws Exception { run(Fault.BEFORE); }
    @Test void success() throws Exception { run(Fault.NONE); }
}
