package com.recsys.recengine;

import com.recsys.common.constant.RedisKeys;
import com.recsys.common.content.ItemCatalogReader;
import com.recsys.common.dto.RecommendResponse;
import com.recsys.recall.RecallProperties;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.ArgumentMatchers.*;
import org.springframework.boot.test.mock.mockito.SpyBean;
import com.recsys.recall.execution.RecallExecution;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 显式运行的首访实验，独立网关进程只访问本次回环端口，PG 与 Redis 随用例销毁。 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties={"server.address=127.0.0.1","management.tracing.enabled=false",
                "spring.cloud.nacos.config.enabled=false","spring.cloud.nacos.discovery.enabled=false",
                "spring.cloud.nacos.config.import-check.enabled=false","spring.cloud.service-registry.auto-registration.enabled=false"})
class RecallGatewayProbe extends RecommendIntegrationTest {
    @MockBean com.recsys.ad.persistence.mapper.sharded.AdCatalogMapper ads;
    @Autowired ItemCatalogReader catalog;
    @Autowired RecallProperties properties;
    @LocalServerPort int port;
    @SpyBean RecallExecution execution;
    @SpyBean com.recsys.recall.MultiChannelRecallService recall;
    @SpyBean com.recsys.rank.PreRankService preRank;
    private final Map<String,Map<String,Integer>> paths=new ConcurrentHashMap<>();

    /** 只在探针中按本批合成用户关联请求线程上的真实调用，不打开 explain，不向响应透传。 */
    private void record(String key,int value) {
        String id=org.slf4j.MDC.get("userId");
        if(id!=null && id.matches("10[0-5][0-9]{2}|20[0-6][0-9]{2}"))
            paths.computeIfAbsent(id,ignored->new ConcurrentHashMap<>()).put(key,value);
    }

    Map<String,Integer> path(long user) {
        return Map.copyOf(paths.getOrDefault(Long.toString(user),Map.of()));
    }

    private void watchPath() {
        doAnswer(call->{
            Object result=call.callRealMethod();
            RecallExecution.ChannelOutcome outcome=call.getArgument(1);
            Integer n=call.getArgument(2);
            record(call.getArgument(0).toString()+"."+outcome.code(),n==null?-1:n);
            return result;
        }).when(execution).channelOutcome(any(),any(),any());
        doAnswer(call->{
            var rows=(java.util.List<?>)call.callRealMethod();
            record("merged",rows.size());
            return rows;
        }).when(recall).recall(any());
        doAnswer(call->{
            record("filtered",((java.util.List<?>)call.getArgument(1)).size());
            var rows=(java.util.List<?>)call.callRealMethod();
            record("preRanked",rows.size());
            return rows;
        }).when(preRank).preRank(anyLong(),any(),any(),any());
    }
    private static final Pattern STARTED=Pattern.compile("Netty started on port:? (\\d+)");

    @Test void compare(@TempDir Path dir) throws Exception {
        if(System.getProperty("batch2.gateway")!=null || System.getProperty("batch2.mixed")!=null) watchPath();
        Path bundle=Path.of(System.getProperty("probe.gateway")).toRealPath();
        assertTrue(Files.isRegularFile(bundle) && bundle.getFileName().toString().startsWith("recsys-gateway-"));
        boolean initialize=Boolean.getBoolean("probe.initialize");
        long cost=0;
        if (initialize) {
            var init=new ColdCatalogInitialization(catalog,properties,true,true);
            long began=System.nanoTime();
            init.afterSingletonsInstantiated();
            cost=(System.nanoTime()-began)/1000;
            assertEquals("READY",init.health().getDetails().get("catalog"));
        }
        assertEquals(2L,jdbc.queryForObject("SELECT count(*) FROM user_behavior",Long.class));
        assertFalse(redis.hasKey(RedisKeys.seenItems(9060)));
        assertFalse(redis.hasKey(RedisKeys.recommendResult(9060,"feed",3,null)));
        long elapsed = cost;
        withGateway(bundle, dir, port, (edge, client, target, startup) -> {
            System.out.printf("GATEWAY initialized=%s initUs=%d startupMs=%d%n",initialize,elapsed,
                    startup);
            var issued=new HashSet<String>();
            var first=read(client,target,9060,"first",issued);
            String key=RedisKeys.recommendResult(9060,"feed",3,null);
            assertTrue(redis.hasKey(key));
            var hot=read(client,target,9060,"hit",issued);
            assertEquals(first.items().stream().map(i->i.itemId()).toList(),hot.items().stream().map(i->i.itemId()).toList());
            read(client,target,9061,"distinct",issued);
            assertTrue(redis.delete(key));
            read(client,target,9060,"invalidate",issued);
            assertEquals(12,issued.size());
            String window=System.getProperty("batch2.gateway");
            if(window!=null) measure(edge,client,target,Path.of(window),issued);
            afterWarmup(client,target,issued);
        });
    }

    @FunctionalInterface
    interface GatewayCheck {
        void verify(Process edge, HttpClient client, int target, long startup) throws Exception;
    }

    /** 只向本次随机端口转发，连同启动失败路径一起回收网关进程。 */
    static void withGateway(Path bundle, Path dir, int port, GatewayCheck check) throws Exception {
        withGateway(bundle, dir, port, Map.of(), check);
    }

    /** 行为闭环只允许覆盖本轮隔离进程的路由和统一认证参数。 */
    static void withGateway(Path bundle, Path dir, int port, Map<String,String> settings, GatewayCheck check) throws Exception {
        Path log=dir.resolve("gateway.log");
        var builder=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                "-Duser.home="+dir,"-Djava.net.preferIPv4Stack=true","-XX:ActiveProcessorCount=2","-Xmx768m",
                "-jar",bundle.toString(),"--spring.profiles.active=static","--server.address=127.0.0.1","--server.port=0",
                "--spring.cloud.nacos.config.enabled=false","--spring.cloud.nacos.discovery.enabled=false",
                "--spring.cloud.nacos.config.import-check.enabled=false","--management.tracing.enabled=false")
                .directory(dir.toFile()).redirectErrorStream(true).redirectOutput(log.toFile());
        var env=builder.environment();
        env.clear();
        env.put("NACOS_ADDR","127.0.0.1:1");
        env.put("NACOS_DISCOVERY","false");
        env.put("REC_ENGINE_PORT",Integer.toString(port));
        for (String k:java.util.List.of("ADVERTISER_PORT","CONSOLE_PORT","BEHAVIOR_PORT")) env.put(k,"1");
        env.putAll(settings);
        long gatewayStart=System.nanoTime();
        Process edge=builder.start();
        try (var client=HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3)).proxy(HttpClient.Builder.NO_PROXY).build()) {
            int target=ready(edge,log);
            check.verify(edge, client, target, TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-gatewayStart));
        } finally {
            edge.destroy();
            if (!edge.waitFor(10,TimeUnit.SECONDS)) {
                edge.destroyForcibly();
                assertTrue(edge.waitFor(5,TimeUnit.SECONDS));
            }
        }
    }

    /** 子类复用同一回环网关和首访断言，单独启动混合组。 */
    void afterWarmup(HttpClient client,int target,HashSet<String> issued) throws Exception { }

    private static int ready(Process process,Path log) throws Exception {
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(90);
        while (System.nanoTime()<end && process.isAlive()) {
            var match=STARTED.matcher(Files.readString(log));
            if (match.find()) return Integer.parseInt(match.group(1));
            Thread.sleep(100);
        }
        String failure=Files.readString(log);
        throw new IllegalStateException(failure.substring(Math.max(0,failure.length()-1400)));
    }

    private RecommendResponse read(HttpClient client,int target,long user,String phase,HashSet<String> issued) throws Exception {
        var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+target+"/api/recommend?userId="+user+"&size=3"))
                .timeout(Duration.ofSeconds(10)).GET().build();
        long start=System.nanoTime();
        var http=client.send(request,HttpResponse.BodyHandlers.ofByteArray());
        long micros=(System.nanoTime()-start)/1000;
        assertEquals(200,http.statusCode());
        var page=objectMapper.readValue(http.body(),RecommendResponse.class);
        System.out.printf("GATEWAY phase=%s us=%d items=%d%n",phase,micros,page.items().size());
        assertEquals(user,page.userId());
        assertEquals(3,page.items().size());
        for(var item:page.items()) {
            assertNotNull(item.exposureId());
            assertTrue(issued.add(item.exposureId()));
        }
        return page;
    }

    record Sample(int seq,long planUs,long sentUs,long endUs,String status,int httpCode,int items,int distinct,int newExposures,Map<String,Integer> path) {}

    /** 正式窗只请求当前进程创建的回环网关。错主体、重复曝光和未知返回都不得缩小分母。 */
    private void measure(Process edge,HttpClient client,int target,Path output,HashSet<String> issued) throws Exception {
        assertFalse(Files.exists(output));
        var calls=new java.util.ArrayList<java.util.concurrent.Future<Sample>>();
        var permits=new java.util.concurrent.Semaphore(16);
        try(var workers=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            long start=System.nanoTime();
            for(int i=0;i<600;i++) {
                int seq=i;
                long due=500000L*i;
                long wait=start+due*1000-System.nanoTime();
                if(wait>0) TimeUnit.NANOSECONDS.sleep(wait);
                assertTrue(edge.isAlive());
                if(!permits.tryAcquire()) {
                    calls.add(java.util.concurrent.CompletableFuture.completedFuture(
                            new Sample(seq,due,-1,(System.nanoTime()-start)/1000,"notSent",0,0,0,0,Map.of())));
                    continue;
                }
                calls.add(workers.submit(()->{
                    long user=10000L+seq;
                    var req=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+target+
                            "/api/recommend?userId="+user+"&size=3")).timeout(Duration.ofSeconds(10)).GET().build();
                    long sent=(System.nanoTime()-start)/1000;
                    String status="error";
                    int code=0,size=0,unique=0,fresh=0;
                    try {
                        var response=client.send(req,HttpResponse.BodyHandlers.ofByteArray());
                        code=response.statusCode();
                        if(code==200) {
                            var page=objectMapper.readValue(response.body(),RecommendResponse.class);
                            if(page==null || page.items()==null) throw new java.io.IOException("invalid page");
                            assertEquals(user,page.userId());
                            size=page.items().size();
                            unique=(int)page.items().stream().map(x->x.itemId()).distinct().count();
                            synchronized(issued) {
                                for(var item:page.items()) if(item.exposureId()!=null && issued.add(item.exposureId())) fresh++;
                            }
                            status=size==0?"empty":size!=3?"wrongSize":unique!=3?"duplicate":
                                    fresh!=3?"exposure":"success";
                        } else status=code==429 || code==503?"refused":"httpError";
                    } catch(java.net.http.HttpTimeoutException timeout) {
                        status="timeout";
                    } catch(java.io.IOException failed) {
                        status=code==200?"malformed":"transport";
                    } finally {
                        permits.release();
                    }
                    return new Sample(seq,due,sent,(System.nanoTime()-start)/1000,status,code,size,unique,fresh,
                            Map.copyOf(paths.getOrDefault(Long.toString(user),Map.of())));
                }));
            }
            var rows=new java.util.ArrayList<Sample>();
            for(var call:calls) rows.add(call.get(15,TimeUnit.SECONDS));
            Files.write(output,objectMapper.writeValueAsBytes(rows),java.nio.file.StandardOpenOption.CREATE_NEW);
            System.out.printf("GATEWAY shareHot=%s leadMs=%d refreshes=%.0f loads=%.0f%n",
                    properties.getCacheBudget().isShareHot(),properties.getCacheBudget().getRefreshAheadMs(),
                    metrics.counter("recsys.recall.hot","outcome","refresh_ahead").count(),
                    metrics.counter("recsys.recall.hot","outcome","database_load").count());
            metrics.find("recsys.recall.hot").counters().forEach(c ->
                    System.out.printf("GATEWAY hot=%s count=%.0f%n",c.getId().getTag("outcome"),c.count()));
            metrics.find("recsys.recall.hot.failure").counters().forEach(c ->
                    System.out.printf("GATEWAY source=%s reason=%s count=%.0f%n",
                            c.getId().getTag("source"),c.getId().getTag("reason"),c.count()));
            assertEquals(600,rows.stream().filter(row->row.status().equals("success")).count());
        }
    }
}
