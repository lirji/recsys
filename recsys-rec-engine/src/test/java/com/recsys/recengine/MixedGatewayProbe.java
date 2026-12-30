package com.recsys.recengine;

import com.recsys.ad.DiagnosticAuction;
import com.recsys.common.dto.RecommendResponse;
import com.recsys.recall.channel.ColdStartRecaller;
import com.recsys.recengine.persistence.mapper.primary.EngineBehaviorMapper;
import com.recsys.recengine.persistence.model.ExposureWrite;
import com.recsys.recengine.personal.PersonalDeliveryPostgresTest;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.SpyBean;
import static java.util.concurrent.TimeUnit.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 08 单窗隔离探针。每次通过继承的 compare 启动新网关、数据库与合成用户。 */
class MixedGatewayProbe extends RecallGatewayProbe {
    @SpyBean ColdStartRecaller cold;
    @Autowired EngineBehaviorMapper behavior;
    private final AtomicBoolean fault=new AtomicBoolean();
    private final AtomicInteger delayed=new AtomicInteger();
    private final Set<String> receipts=ConcurrentHashMap.newKeySet();
    private final Map<String,Object> samples=new LinkedHashMap<>();

    record Row(int seq,String kind,long planUs,long sentUs,long endUs,String status,Map<String,Integer> path) {}

    @Override void afterWarmup(HttpClient client,int target,HashSet<String> issued) throws Exception {
        String mode=System.getProperty("batch2.mode","");
        assertTrue(Set.of("alone","background","fault","smoke").contains(mode));
        var root=Files.createDirectory(Path.of(System.getProperty("batch2.mixed")).toAbsolutePath());
        receipts.addAll(issued);
        doAnswer(call->{
            if(fault.get()) {
                delayed.incrementAndGet();
                try { Thread.sleep(250); }
                catch(InterruptedException e) { Thread.currentThread().interrupt(); return List.of(); }
            }
            return call.callRealMethod();
        }).when(cold).recall(any());
        PersonalDeliveryPostgresTest.withMixedSearch(redis,search->runWindow(client,target,search,mode,root));
    }

    /** 前 30 秒预热，正式段中间一分钟只延迟 COLD。后台进程退出前始终有明确的停止标记。 */
    private void runWindow(HttpClient client,int target,Consumer<UUID> search,String mode,Path root) throws Exception {
        boolean smoke=mode.equals("smoke");
        boolean load=mode.equals("background") || mode.equals("fault");
        int warm=smoke?0:60, total=smoke?20:660;
        Process background=null;
        var calls=new ArrayList<Future<Row>>();
        var permits=new Semaphore(16);
        try(var workers=Executors.newVirtualThreadPerTaskExecutor()) {
            if(load) {
                background=new ProcessBuilder("python3","-B","../scripts/batch2_mixed_background.py",root.toString())
                        .redirectErrorStream(true).redirectOutput(root.resolve("activity.log").toFile()).start();
                long limit=System.nanoTime()+SECONDS.toNanos(240);
                while(!Files.exists(root.resolve("features.log"))) {
                    assertTrue(background.isAlive() && System.nanoTime()<limit,"后台未就绪");
                    Thread.sleep(250);
                }
            }
            snapshot("start");
            long start=System.nanoTime(),wall=System.currentTimeMillis();
            System.out.printf("MIXED started mode=%s epoch=%d%n",mode,wall);
            for(int i=0;i<total;i++) {
                int seq=i;
                long due=500000L*i;
                NANOSECONDS.sleep(start+due*1000-System.nanoTime());
                if(i%20==0) {
                    if(load) assertTrue(background.isAlive(),"后台提前退出");
                    snapshot("t"+(i/2));
                    if(i%120==0) System.out.printf("MIXED seq=%d mode=%s%n",i,mode);
                }
                fault.set(mode.equals("fault") && i>=300 && i<420);
                String kind=switch(i%10) {case 2,6 -> "search"; case 4 -> "ad"; case 8 -> "write"; default -> "feed";};
                if(!permits.tryAcquire()) {
                    calls.add(CompletableFuture.completedFuture(new Row(i,kind,due,-1,elapsed(start),"notSent",Map.of())));
                    continue;
                }
                calls.add(workers.submit(()->{
                    long sent=elapsed(start);
                    String status;
                    try { status=execute(client,target,search,kind,seq); }
                    catch(com.recsys.platform.web.PublicHttpException e) { status=e.errorCode().name(); }
                    catch(HttpTimeoutException e) { status="timeout"; }
                    catch(Exception | AssertionError e) { status=e.getClass().getSimpleName(); }
                    finally { permits.release(); }
                    return new Row(seq,kind,due,sent,elapsed(start),status,path(20000L+seq));
                }));
            }
            NANOSECONDS.sleep(start+total*500000000L-System.nanoTime());
            fault.set(false);
            Files.createFile(root.resolve("stop"));
            long end=System.nanoTime();
            var rows=new ArrayList<Row>();
            for(var call:calls) rows.add(call.get(15,SECONDS));
            save(root,"windows.json",Map.of("mode",mode,"startMs",wall,"warmup",warm,"rows",rows,"delayed",delayed.get()));
            snapshot("end");
            NANOSECONDS.sleep(end+SECONDS.toNanos(2)-System.nanoTime());
            var recovery=new ArrayList<String>();
            for(int i=0;i<20;i++) recovery.add(execute(client,target,search,"feed",1000+i));
            snapshot("probes");
            if(!smoke) NANOSECONDS.sleep(end+SECONDS.toNanos(60)-System.nanoTime());
            snapshot("recovered");
            // 逐个绑定操作号、物品和用户，避免总数相同时漏掉串号或重复写。
            var expected=new HashSet<String>();
            for(int i=8;i<total;i+=10) expected.add((30000L+i)+"/"+operation(i));
            var persisted=jdbc.queryForList("""
                    SELECT user_id::text || '/' || exposure_id FROM user_behavior WHERE user_id BETWEEN 30000 AND 30659
                    AND action='IMPRESSION' AND scene='feed' AND bucket='mixed08' AND item_id=1
                    """,String.class);
            int writes=persisted.size();
            save(root,"recovery.json",Map.of("probes",recovery,"writes",writes,"samples",samples));
            assertEquals(total/10,writes);
            assertEquals(expected,new HashSet<>(persisted));
            assertEquals(20,Collections.frequency(recovery,"success"));
            assertTrue(rows.stream().allMatch(r->r.status.equals("success")), "存在非成功请求，检查 windows.json");
            assertEquals(mode.equals("fault"),delayed.get()>0);
            assertEquals(16,permits.availablePermits());
            assertEquals(0,metrics.get("recsys.recall.requests.active").gauge().value());
            for(String pool:List.of("hot-redis","hot-database","recall-fast","recall-slow","recall-prefetch"))
                for(String gauge:List.of("active","queued"))
                    assertEquals(0,metrics.get("recsys.executor."+gauge).tag("pool",pool).gauge().value(),pool);
        } finally {
            fault.set(false);
            if(background!=null) {
                if(!Files.exists(root.resolve("stop"))) Files.createFile(root.resolve("stop"));
                assertTrue(background.waitFor(180,SECONDS),"后台未退出");
                assertEquals(0,background.exitValue(),"后台失败");
            }
        }
    }

    private static long elapsed(long start) { return NANOSECONDS.toMicros(System.nanoTime()-start); }

    private static UUID operation(int seq) {
        return UUID.nameUUIDFromBytes(("mixed08-"+seq).getBytes(StandardCharsets.UTF_8));
    }

    /** 搜索使用本人交付服务，行为使用引擎的真实曝光写接口。广告试算不接入资金链。 */
    private String execute(HttpClient client,int target,Consumer<UUID> search,String kind,int seq) throws Exception {
        UUID id=operation(seq);
        switch(kind) {
            case "search" -> search.accept(id);
            // 同 CTR 下 GSP 为次高出价 50 加最小增量 1（微元）。
            case "ad" -> assertEquals(51,DiagnosticAuction.winningPrice(200+seq,.5,50,.5));
            case "write" -> assertEquals(1,behavior.appendExposures(30000L+seq,"feed","mixed08","IMPRESSION",
                    List.of(new ExposureWrite(1L,id.toString(),1))));
            case "feed" -> {
                long user=20000L+seq;
                var req=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+target+"/api/recommend?userId="+user+"&size=3"))
                        .timeout(Duration.ofSeconds(10)).GET().build();
                var response=client.send(req,HttpResponse.BodyHandlers.ofByteArray());
                if(response.statusCode()!=200) return "http"+response.statusCode();
                var page=objectMapper.readValue(response.body(),RecommendResponse.class);
                if(page.userId()!=user) return "wrongUser";
                if(page.items().size()!=3) return page.items().isEmpty()?"empty":"short";
                var seen=new HashSet<Long>();
                for(var item:page.items()) {
                    if(item.itemId()<1 || item.itemId()>12 || !seen.add(item.itemId())) return "badItem";
                    if(item.exposureId()==null || !receipts.add(item.exposureId())) return "badExposure";
                }
            }
            default -> throw new IllegalArgumentException();
        }
        return "success";
    }

    private void save(Path root,String file,Object data) throws Exception {
        Files.write(root.resolve(file),objectMapper.writeValueAsBytes(data),StandardOpenOption.CREATE_NEW);
    }

    /** 只读有界的运行时指标；排除任何带用户、URL 或 SQL 的标签。 */
    private void snapshot(String phase) {
        var row=new TreeMap<String,Double>();
        for(var meter:metrics.getMeters()) {
            var id=meter.getId();
            String name=id.getName();
            if(!name.startsWith("recsys.recall.") && !name.startsWith("recsys.executor.")
                    && !name.startsWith("hikaricp.connections.") && !name.equals("jvm.gc.pause")
                    && !name.equals("process.cpu.usage")) continue;
            String key=name;
            for(String tag:List.of("pool","channel","outcome","reason","source","action","cause"))
                if(id.getTag(tag)!=null) key+="|"+tag+"="+id.getTag(tag);
            for(var m:meter.measure()) if(Double.isFinite(m.getValue())) row.put(key+"|"+m.getStatistic(),m.getValue());
        }
        samples.put(phase,row);
    }
}
