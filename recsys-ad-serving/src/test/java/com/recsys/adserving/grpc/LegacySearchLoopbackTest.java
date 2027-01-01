package com.recsys.adserving.grpc;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.ad.*;
import com.recsys.ad.persistence.mapper.sharded.AdCatalogMapper;
import com.recsys.common.ad.*;
import com.recsys.common.constant.RedisKeys;
import com.recsys.common.dto.RecommendItem;
import com.recsys.common.dto.RecommendResponse;
import com.recsys.common.query.StructuredQuery;
import com.recsys.persistence.spring.SpringSqlSessions;
import com.recsys.proto.AdProtoMapper;
import com.recsys.proto.ad.v1.AdServingServiceGrpc;
import com.recsys.proto.ad.v1.AdsReply;
import com.recsys.proto.ad.v1.SearchAdsRequest;
import com.recsys.rank.RankRouter;
import com.recsys.recengine.*;
import com.recsys.recengine.ad.GrpcAdServingGateway;
import com.recsys.recengine.ad.InProcessAdServingGateway;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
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
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;

import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 旧搜索没有客户端操作号。真实回环在写入前或写入后拒绝首次响应，暴露应用层重发。 */
@Testcontainers
@Tag("money-chain")
class LegacySearchLoopbackTest {
    /** 严格 JSON 客户端须能读新旧响应，同时拒绝文本和数值冲突。 */
    @org.junit.jupiter.api.Test
    void exactFeedIdentifiersRoundTrip() throws Exception {
        var mapper = new ObjectMapper();
        var entry = new FeedEntry(true, Long.MAX_VALUE, 9007199254740993L, 1, 1.0, "test", List.of("AD"));
        var json = mapper.valueToTree(entry);
        assertEquals("9007199254740993", json.required("adIdText").asText());
        assertEquals(Long.toString(Long.MAX_VALUE), json.required("itemIdText").asText());
        assertEquals(entry, mapper.treeToValue(json, FeedEntry.class));
        var fields = (com.fasterxml.jackson.databind.node.ObjectNode) json;
        fields.remove(List.of("adIdText", "itemIdText"));
        assertEquals(entry, mapper.treeToValue(fields, FeedEntry.class));
        fields.put("adIdText", "9007199254740992");
        assertThrows(com.fasterxml.jackson.databind.JsonMappingException.class,
                () -> mapper.treeToValue(fields, FeedEntry.class));
    }

    @Container static final PostgreSQLContainer<?> DB = new PostgreSQLContainer<>("postgres:16-alpine");
    @Container static final GenericContainer<?> CACHE = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
    private static final StructuredQuery QUERY = new StructuredQuery("dawn station", "dawn station", null, null, null, null);
    private final AdProperties props = new AdProperties();
    private final AtomicInteger calls = new AtomicInteger();
    private JdbcTemplate jdbc;
    private LettuceConnectionFactory connection;
    private StringRedisTemplate redis;
    private AdEventLogger logger;
    private AdOutcomeService outcomes;

    @BeforeAll static void schema() throws Exception {
        var ds = new DriverManagerDataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword());
        var db = new JdbcTemplate(ds);
        db.execute("""
                CREATE TABLE ad_conversion_fact(event_id text PRIMARY KEY,advertiser_id bigint,user_id bigint,
                   objective text,conversion_value float8,occurred_at timestamp)
                """);
        db.execute("""
                CREATE TABLE IF NOT EXISTS ad_event(request_id text, query text, user_id bigint,
                  ad_id bigint, bidword_id bigint, position int, event_type text, pctr float8,
                  pctr_calib float8, ecpm float8, charged_price numeric, relevance float8,
                  ad_bucket text, creative_id bigint,id bigserial primary key,
                  ts timestamp DEFAULT (now() AT TIME ZONE 'Asia/Shanghai'),
                  CHECK(request_id<>'reject' OR event_type<>'CONVERSION'));
                """);
        db.execute(new org.springframework.core.io.ClassPathResource("db/ad-legacy/V001__verified.sql")
                .getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
    }
    private final UpliftAssignmentService assignment = mock(UpliftAssignmentService.class);
    private final GuaranteedDeliveryService guaranteed = mock(GuaranteedDeliveryService.class);
    private final CompletableFuture<SearchAdsResponse> auction = new CompletableFuture<>();

    @BeforeEach void setup() throws Exception {
        var ds = new DriverManagerDataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword());
        jdbc = new JdbcTemplate(ds);
        jdbc.execute("TRUNCATE ad_event,ad_legacy_v1.verified,ad_legacy_v1.accepted,ad_conversion_fact");
        connection = new LettuceConnectionFactory(CACHE.getHost(), CACHE.getMappedPort(6379));
        connection.afterPropertiesSet();
        redis = new StringRedisTemplate(connection);
        redis.delete(redis.keys("ad:*"));
        var sql = new SqlSessionTemplate(SpringSqlSessions.create(ds, "classpath*:mapper/ad/addb/Ad*Mapper.xml"));
        outcomes = new AdOutcomeService(sql.getMapper(com.recsys.ad.persistence.mapper.addb.AdConversionFactMapper.class));
        logger = new AdEventLogger(sql, mock(AdCatalogMapper.class), redis);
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
        var creative = mock(CreativeSelector.class);
        String title = "Dawn Station (2012) V1";
        if (input != null) {
            var row = Files.readAllLines(Path.of(input, "ad_creative.csv")).get(5).split(",");
            assertEquals("20", row[0]);
            assertEquals("75000002", row[1]);
            assertEquals("active", row[4]);
            assertEquals("approved", row[5]);
            title = row[2];
        }
        when(creative.selectFor(any())).thenReturn(Map.of(ad.adId(), new CreativeSelector.Choice(20, title)));
        when(recall.recall(any())).thenReturn(List.of(candidate));
        when(relevance.filter(any())).thenReturn(List.of(candidate));
        doReturn(List.of(candidate)).when(pacing).filterBudget(any());
        when(audience.filter(anyLong(), any())).thenReturn(List.of(candidate));
        when(bidding.auction(any(), any(), any(), any(), any(), any(), any(), anyInt(), anyDouble(), any()))
                .thenReturn(List.of(ad));
        return new AdPipeline(recall, relevance, pacing, bidding, logger, mock(AdCatalogReader.class),
                mock(RankRouter.class), props, new SimpleMeterRegistry(), new AntiFraudService(redis,props),
                mock(AdEmbeddingSimilarity.class), creative, audience, guaranteed,
                mock(DfmCvrService.class), mock(UpliftService.class), assignment, outcomes);
    }

    private int spent() {
        return redis.keys("ad:budget:74000001:*").stream().mapToInt(k -> Integer.parseInt(redis.opsForValue().get(k))).sum();
    }

    private void historical(String request,String charge) {
        jdbc.update("""
                INSERT INTO ad_event(request_id,user_id,ad_id,position,event_type,charged_price)
                VALUES(?,42,75000003,1,'IMPRESSION',0.70)
                """,request);
        jdbc.update("""
                INSERT INTO ad_legacy_v1.verified
                SELECT request_id,ad_id,id,74000001,user_id,position,?,70,ts::date,'verified-test'
                FROM ad_event WHERE request_id=?
                """,charge,request);
        redis.opsForValue().set(RedisKeys.adExposure(request,75000003),"74000001;20;1;1;0.70;1;"+charge);
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
    void durableConversion(boolean rpc) throws Exception {
        var pipeline=pipeline();
        var server=NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1",0))
                .addService(new AdServingGrpcService(pipeline,null)).build().start();
        var channel=ManagedChannelBuilder.forAddress("127.0.0.1",server.getPort()).usePlaintext().build();
        try {
            var remote=new GrpcAdServingGateway();
            ReflectionTestUtils.setField(remote,"stub",AdServingServiceGrpc.newBlockingStub(channel).withDeadlineAfter(30,TimeUnit.SECONDS));
            com.recsys.recengine.ad.AdServingGateway api=rpc?remote:new InProcessAdServingGateway(pipeline);
            var controller=new SearchAdsController(new SearchAdsOrchestrator((raw,user)->QUERY,
                    mock(ExperimentService.class),api,props,mock(TraceIds.class)),mock(FeedOrchestrator.class));
            var mvc=MockMvcBuilders.standaloneSetup(controller)
                    .setControllerAdvice(new com.recsys.platform.web.GlobalExceptionHandler())
                    .defaultRequest(get("/").accept(org.springframework.http.MediaType.APPLICATION_JSON)).build();
            for(String operation:List.of("click","conversion")) {
                var request=org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/ad/"+operation)
                        .param("requestId","unverified").param("adId","75000003").param("userId","42");
                mvc.perform(request).andExpect(status().isForbidden());
                jdbc.execute("ALTER SCHEMA ad_legacy_v1 RENAME TO offline_legacy");
                try {
                    mvc.perform(request).andExpect(status().isForbidden());
                } finally { jdbc.execute("ALTER SCHEMA offline_legacy RENAME TO ad_legacy_v1"); }
            }
            historical("reject","CPA");
            historical("good","CPA");
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/ad/conversion")
                    .param("requestId","reject").param("adId","75000003").param("userId","42"))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.code")
                            .value("AD_WRITE_RESULT_UNKNOWN"));
            System.out.printf("legacy rpc=%s noMigration=403 missingProof=403 eventWrite=503%n",rpc);
            var failure=assertThrows(RuntimeException.class,()->api.recordConversion("reject",75000003,42),
                    ()->"unexpected success rpc="+rpc+" cents="+spent()+" outcome="+jdbc.queryForObject(
                            "SELECT count(*) FROM ad_conversion_fact",Integer.class));
            System.out.printf("legacy rpc=%s reject=%s cents=%d%n",rpc,failure.getClass(),spent());
            assertEquals(0,spent());
            assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM ad_conversion_fact",Integer.class));
            assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM ad_legacy_v1.accepted",Integer.class));
            // 先争同一笔再串行重放，覆盖双方都没有读到原受理记录的首写竞争。
            var barrier=new java.util.concurrent.CyclicBarrier(6);
            try(var pool=java.util.concurrent.Executors.newFixedThreadPool(6)) {
                var jobs=java.util.stream.IntStream.range(0,6).mapToObj(i->pool.submit(()->{
                    barrier.await(5,TimeUnit.SECONDS);
                    api.recordConversion("good",75000003,42);
                    return true;
                })).toList();
                for(var job:jobs) assertTrue(job.get(15,TimeUnit.SECONDS));
            }
            for(int i=0;i<2;i++) api.recordConversion("good",75000003,42);
            assertEquals(70,spent());
            assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM ad_event WHERE event_type='CONVERSION'",Integer.class));
            assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM ad_conversion_fact",Integer.class));
            assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM ad_legacy_v1.accepted",Integer.class));
            System.out.printf("legacy rpc=%s simultaneous=6 replay=2 cents=%d accepted=%s%n",rpc,spent(),
                    jdbc.queryForMap("SELECT * FROM ad_legacy_v1.accepted"));
        } finally {
            channel.shutdownNow().awaitTermination(5,TimeUnit.SECONDS);
            server.shutdownNow().awaitTermination(5,TimeUnit.SECONDS);
        }
    }

    @Test void serialAndConcurrentReplay() throws Exception {
        historical("good","CPA");
        var api=new InProcessAdServingGateway(pipeline());
        for(int i=0;i<2;i++) api.recordConversion("good",75000003,42);
        try(var pool=java.util.concurrent.Executors.newFixedThreadPool(6)) {
            var jobs=java.util.stream.IntStream.range(0,6).mapToObj(i->
                    pool.submit(()->api.recordConversion("good",75000003,42))).toList();
            for(var job:jobs) job.get(5,TimeUnit.SECONDS);
        }
        int events=jdbc.queryForObject("SELECT count(*) FROM ad_event WHERE event_type='CONVERSION'",Integer.class);
        int facts=jdbc.queryForObject("SELECT count(*) FROM ad_conversion_fact",Integer.class);
        System.out.printf("legacy request=good calls=8 events=%d facts=%d cents=%d%n",events,facts,spent());
        assertEquals(1,events);
        assertEquals(1,facts);
        assertEquals(70,spent());
        assertEquals(70,jdbc.queryForObject("SELECT sum(spent) FROM ad_legacy_v1.accepted",Integer.class));
    }

    @Test void staleCacheWrongOwnerOrExistingFactsCannotCreateAnotherCharge() throws Exception {
        var api=new InProcessAdServingGateway(pipeline());
        historical("mismatch","CPA");
        historical("expired","CPA");
        historical("legacy","CPA");
        historical("collision","CPA");
        historical("price","CPA");
        historical("ambiguous","CPA");
        jdbc.update("UPDATE ad_event SET ts=ts-interval '3 hours' WHERE request_id='expired'");
        jdbc.update("UPDATE ad_event SET charged_price=0.69 WHERE request_id='price'");
        jdbc.update("INSERT INTO ad_event(request_id,user_id,ad_id,event_type) VALUES('legacy',42,75000003,'CONVERSION'),('ambiguous',42,75000003,'IMPRESSION')");
        jdbc.update("INSERT INTO ad_conversion_fact(event_id) VALUES('attributed:collision:75000003')");
        redis.opsForValue().set(RedisKeys.adExposure("cache-only",75000003),"74000001;20;1;1;0.70;1;CPA");
        assertThrows(RuntimeException.class,()->api.recordConversion("mismatch",75000003,43));
        for(String request:List.of("expired","legacy","collision","price","ambiguous","cache-only","unknown"))
            assertThrows(RuntimeException.class,()->api.recordConversion(request,75000003,42));
        assertEquals(0,spent());
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM ad_legacy_v1.accepted",Integer.class));
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM ad_event WHERE event_type='CONVERSION'",Integer.class));
        // 缓存篡改不影响原始报价。同一用户和广告的第二次核验展示仍可独立结算。
        historical("next","CPA");
        redis.opsForValue().set(RedisKeys.adExposure("mismatch",75000003),"999;20;1;1;90;1;CPC");
        api.recordConversion("mismatch",75000003,42);
        api.recordConversion("next",75000003,42);
        assertEquals(140,spent());
        var key=redis.keys("ad:budget:74000001:*").iterator().next();
        var pacing=new PacingService(mock(AdCatalogMapper.class),redis,props);
        ReflectionTestUtils.invokeMethod(pacing,"project",74000001L,key.substring(key.length()-8),70L);
        assertEquals(140,spent());
        redis.delete(key);
        api.recordConversion("next",75000003,42);
        assertEquals(140,spent());
    }

    @Test void historicalClickAndConversionChargeOnlyTheirOriginalType() throws Exception {
        var api=new InProcessAdServingGateway(pipeline());
        for(var type:List.of("CPM","CPA","CPC")) {
            historical(type,type);
            for(int i=0;i<2;i++) {
                api.recordClick(type,75000003,42);
                api.recordConversion(type,75000003,42);
            }
        }
        assertEquals(6,jdbc.queryForObject("SELECT count(*) FROM ad_legacy_v1.accepted",Integer.class));
        assertEquals(List.of("CPA:CONVERSION","CPC:CLICK"),jdbc.queryForList("""
                SELECT charge||':'||kind FROM ad_legacy_v1.accepted JOIN ad_legacy_v1.verified USING(request_id,ad_id)
                WHERE spent>0 ORDER BY charge
                """,String.class));
        assertEquals(140,spent());
    }

    enum Page { FREQUENCY, DUPLICATE, LATE_DUPLICATE, CLIPPED, NO_SLOT, EMPTY, TIMEOUT, FEED, SEARCH }

    /** 逐请求等到竞价及异步写队列真正退出，防止自然超时后的迟写漏检。 */
    @ParameterizedTest
    @EnumSource(Page.class)
    void observationOnly(Page page) throws Exception {
        var gateway = new InProcessAdServingGateway(pipeline()) {
            @Override public SearchAdsResponse searchAds(long user, StructuredQuery sq, int slots,
                                                         String scene, String bucket, double reserve) {
                var response = super.searchAds(user, sq, slots, scene, bucket, reserve);
                auction.complete(response);
                return response;
            }
        };
        var meters = new SimpleMeterRegistry();
        var search = new SearchAdsOrchestrator((raw, user) -> QUERY, mock(ExperimentService.class),
                gateway, props, mock(TraceIds.class), meters);
        var natural = mock(RecommendOrchestrator.class);
        var original = new RecommendItem(73000001, 1, List.of(), "organic");
        var duplicate = new RecommendItem(73000002, 1, List.of(), "organic");
        var items = switch (page) {
            case EMPTY -> List.<RecommendItem>of();
            case DUPLICATE -> List.of(duplicate, original);
            case LATE_DUPLICATE -> List.of(original, duplicate);
            default -> List.of(original, new RecommendItem(73000003, 1, List.of(), "organic"));
        };
        if (page == Page.TIMEOUT) when(natural.recommend(any())).thenThrow(new CompletionException(
                new TimeoutException()));
        else when(natural.recommend(any())).thenReturn(new RecommendResponse(42, "search", items, "trace"));
        if (page == Page.EMPTY) props.getAdLoad().setSlots(List.of(1));
        if (page == Page.NO_SLOT) props.getAdLoad().setSlots(List.of());
        String day = java.time.LocalDate.now().format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE);
        String freq = RedisKeys.adFreq(42, 75000002, day);
        String owner = RedisKeys.adFreqAdvertiser(42, 74000001, day);
        if (page == Page.FREQUENCY) redis.opsForValue().set(freq, "3");
        if (page == Page.NO_SLOT) {
            // 保量广告即便被挑中也不得在无位置时推进合约交付计数。
            var gd = new SponsoredAd(75000002, 73000002, 74000001, 0, "Dawn Station (2012) V1",
                    AdChannel.HOT_AD, 0, 1, 1, 0, 0, 0, .70, 1, 20, "CPM");
            when(guaranteed.select(42, 1)).thenReturn(Optional.of(new GuaranteedDeliveryService.GdSelection(gd, 99)));
        }
        var feed = new FeedOrchestrator(natural, search, new AdMixer(props), new FrequencyCapService(redis, props), props);
        List<Integer> positions = List.of();
        int size = page == Page.CLIPPED ? 1 : 2;
        try {
            if (page == Page.TIMEOUT) {
                assertThrows(CompletionException.class, () -> feed.feed(42, QUERY.raw(), size, "search"));
            } else {
                var mvc = MockMvcBuilders.standaloneSetup(new SearchAdsController(search, feed)).build();
                var request = page == Page.SEARCH ? get("/api/search-ads").param("slots", "1")
                        : get("/api/feed").param("size", String.valueOf(size));
                var payload = mvc.perform(request.accept("application/json").param("q", QUERY.raw()).param("userId", "42"))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
                String requestId = auction.get(10, TimeUnit.SECONDS).requestId();
                if (page == Page.SEARCH) {
                    var response = new ObjectMapper().readValue(payload, SearchAdsResponse.class);
                    assertEquals(requestId, response.requestId());
                    positions = response.ads().stream().map(SponsoredAd::position).toList();
                } else {
                    var response = new ObjectMapper().readValue(payload, BlendedFeedResponse.class);
                    assertEquals(requestId, response.requestId());
                    positions = response.entries().stream().filter(FeedEntry::ad).map(FeedEntry::position).toList();
                    assertTrue(response.entries().size() <= size);
                }
            }
        } finally {
            ReflectionTestUtils.invokeMethod(feed, "shutdown");
        }
        var response = auction.get(10, TimeUnit.SECONDS);
        assertEquals(1, response.ads().size());
        assertEquals(20, response.ads().getFirst().creativeId());
        drainEvents();
        int impressions = jdbc.queryForObject("SELECT count(*) FROM ad_event", Integer.class);
        boolean attribution = redis.hasKey(RedisKeys.adExposure(response.requestId(), 75000002));
        System.out.printf("page=%s id=%s won=1 positions=%s impressions=%d attribution=%s freq=%s spentCents=%d%n",
                page, response.requestId(), positions, impressions, attribution, redis.opsForValue().get(freq), spent());
        assertEquals(switch (page) {
            case FEED -> List.of(2);
            case SEARCH -> List.of(1);
            default -> List.of();
        }, positions);
        assertEquals(page == Page.FREQUENCY ? "3" : page == Page.FEED ? "1" : null, redis.opsForValue().get(freq));
        assertEquals(page == Page.FEED ? "1" : null, redis.opsForValue().get(owner));
        assertEquals(positions.size(), meters.get("recsys.ad.fill").counter().count());
        assertEquals(0, impressions);
        assertFalse(attribution);
        assertEquals(0, spent());
        verifyNoInteractions(assignment);
        verify(guaranteed).select(42, 1);
        verify(guaranteed, never()).recordDelivery(anyLong());
    }

    private void drainEvents() throws Exception {
        ((ExecutorService) ReflectionTestUtils.getField(logger, "executor")).submit(() -> {}).get(5, TimeUnit.SECONDS);
    }

    enum Fault { BEFORE, AFTER, CANDIDATES_LOST, NONE }

    private void run(Fault fault) throws Exception {
        assertEquals(0, spent());
        var service = new AdServingGrpcService(pipeline(), null) {
            @Override public void searchCandidates(SearchAdsRequest request, StreamObserver<AdsReply> downstream) {
                int attempt = calls.incrementAndGet();
                if (attempt == 1 && fault == Fault.BEFORE) {
                    downstream.onError(Status.UNAVAILABLE.asRuntimeException());
                    return;
                }
                super.searchCandidates(request, new StreamObserver<>() {
                    @Override public void onNext(AdsReply reply) {
                        if (fault == Fault.AFTER) {
                            // 仅故障夹具模拟旧服务越界写入。保留 ad1 对真实已提交、丢响应的回归。
                            var winners = AdProtoMapper.fromProto(reply.getAdsList());
                            logger.logImpressions(reply.getRequestId(), QUERY.normalized(), 42, winners, "default");
                            for (var ad : winners) redis.opsForValue().increment(
                                    RedisKeys.adBudget(ad.advertiserId(),"before-cutover"),Math.round(ad.chargedPrice()*100));
                            await().atMost(Duration.ofSeconds(5)).until(() ->
                                    redis.hasKey(RedisKeys.adExposure(reply.getRequestId(), 75000002))
                                    && jdbc.queryForObject("SELECT count(*) FROM ad_event WHERE request_id=?",
                                    Integer.class, reply.getRequestId()) == 1);
                        }
                        if (attempt == 1 && (fault == Fault.AFTER || fault == Fault.CANDIDATES_LOST)) {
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
                            var reply = gateway.searchAds(42, QUERY, 1, "search", "default", .1);
                            assertEquals(1, reply.ads().size());
                            assertEquals(20, reply.ads().getFirst().creativeId());
                            var legacy = AdServingServiceGrpc.newBlockingStub(channel).withDeadlineAfter(5, TimeUnit.SECONDS)
                                    .searchAds(SearchAdsRequest.newBuilder().setRawQuery(QUERY.raw()).setUserId(42).build());
                            assertEquals(1, legacy.getAdsCount());
                            drainEvents();
                            assertTrue(redis.keys("ad:expo:*").isEmpty());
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
                        int committed = fault == Fault.AFTER ? 1 : 0;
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
    @Test void candidatesResponseLost() throws Exception { run(Fault.CANDIDATES_LOST); }
    @Test void success() throws Exception { run(Fault.NONE); }
}
