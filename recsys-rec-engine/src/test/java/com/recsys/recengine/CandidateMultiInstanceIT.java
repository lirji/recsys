package com.recsys.recengine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.common.dto.RecommendItem;
import com.recsys.recengine.filter.SeenRedis;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** 07 两个 JVM 各建自己的编排器、合并请求表和连接，延迟点在最终写缓存之前。 */
public class CandidateMultiInstanceIT {
    @TempDir Path dir;

    @Test void lateFillCannotReplaceNewGeneration() throws Exception {
        race();
    }

    @Test void generationChangeBeforePublicationRejectsLeader() throws Exception {
        Files.createFile(dir.resolve("before-review"));
        race();
    }

    private void race() throws Exception {
        try(var redis=new GenericContainer<>("redis:7-alpine").withExposedPorts(6379)) {
            redis.start();
            race(dir,redis,null);
        }
    }

    /** 真实消费者在父进程驱动；子进程不直写反馈，屏障仅在测试临时目录内可见。 */
    @FunctionalInterface
    public interface Projection {
        void apply(long item) throws Exception;
    }

    /** 将首次点击、重复投递和并发回填串到独占 Kafka 组，沿用直接 Redis 路径的全部断言。 */
    public static void projectedRace(Path dir,GenericContainer<?> redis,Projection projection) throws Exception {
        Files.createFile(dir.resolve("before-review"));
        Files.createFile(dir.resolve("consumer"));
        projection.apply(21L);
        race(dir,redis,projection);
    }

    private static void race(Path dir,GenericContainer<?> redis,Projection projection) throws Exception {
        var a=worker(dir,redis,"A");
        try {
            var b=worker(dir,redis,"B");
            try {
                if(projection!=null) {
                    // A 停于签发前并发起换代，B 在投影完成后先读。第二次换代触发两个进程并发回源。
                    for(long item:List.of(1L,2L)) {
                        waitFor(dir.resolve("requested-"+item));
                        long start = System.nanoTime();
                        projection.apply(item);
                        long confirmed = System.nanoTime();
                        Files.createFile(dir.resolve("projected-"+item));
                        if (item == 1) {
                            waitFor(dir.resolve("advanced"));
                            long page = System.nanoTime();
                            System.out.printf("EVENT3 observer=parent projection_and_replay_us=%d barrier_to_B_page_us=%d total_us=%d%n",
                                    (confirmed-start)/1000, (page-confirmed)/1000, (page-start)/1000);
                        }
                    }
                }
                for(var proc:List.of(a,b)) {
                    assertTrue(proc.waitFor(55,TimeUnit.SECONDS));
                    assertFalse(Files.exists(dir.resolve("stale")),"最终签发前已换代仍返回刚看过的物品");
                    var role=proc==a?"A":"B";
                    assertEquals(0,proc.exitValue(),()->"子进程 "+role+" 失败");
                }
                System.out.printf("EVENT3 engines=2 consumer=%s callsA=%s callsB=%s damaged_rejected=2 recovered=2%n",
                        projection != null, Files.readString(dir.resolve("A.calls")), Files.readString(dir.resolve("B.calls")));
                var left=Files.readAllLines(dir.resolve("A.ids"));
                var right=Files.readAllLines(dir.resolve("B.ids"));
                int perEngine=projection==null?84:132; // 积压期间每进程无提示和有提示各 8 页，合计额外 48 个交付编号。
                assertEquals(perEngine,left.size());
                assertEquals(perEngine,right.size());
                assertEquals(2L*perEngine,java.util.stream.Stream.concat(left.stream(),right.stream()).distinct().count());
            } finally {
                if(b.isAlive()) b.destroyForcibly().waitFor();
            }
        } finally {
            if(a.isAlive()) a.destroyForcibly().waitFor();
        }
    }

    /** Kafka 已确认写入、尚未恢复消费。两个引擎都完成本轮请求后，父进程才允许换代。 */
    public static void observeLag(Path dir,String phase) throws Exception {
        Files.createFile(dir.resolve(phase));
        waitFor(dir.resolve(phase+"DoneA"));
        waitFor(dir.resolve(phase+"DoneB"));
    }

    /** 消费路径仅请求父进程投递；原交错回归继续直接写入独占 Redis。 */
    static void advance(Path dir,StringRedisTemplate redis,long user,long item) throws Exception {
        if(Files.exists(dir.resolve("consumer"))) {
            Files.createFile(dir.resolve("requested-"+item));
            waitFor(dir.resolve("projected-"+item));
        } else {
            SeenRedis.add(redis,user,item);
            if(item==1L) SeenRedis.add(redis,user,item);
        }
    }

    private static Process worker(Path dir,GenericContainer<?> redis,String role) throws Exception {
        var builder=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin/java").toString(),
                "-XX:ActiveProcessorCount=2","-Xmx384m","-cp",System.getProperty("surefire.test.class.path"),
                CandidateMultiInstanceIT.class.getName(),role,dir.toString(),redis.getHost(),redis.getMappedPort(6379).toString());
        builder.environment().clear();
        return builder.redirectErrorStream(true).redirectOutput(dir.resolve(role+".log").toFile()).start();
    }

    /** 文件仅表示测试屏障。代号、曝光和缓存结果从服务实际返回值核对。 */
    static void waitFor(Path file) {
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(30);
        while(!Files.exists(file)) {
            if(System.nanoTime()>deadline) throw new AssertionError("屏障超时 "+file.getFileName());
            try { Thread.sleep(10); }
            catch(InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
        }
    }

    public static void main(String[] args) throws Exception {
        var factory=new LettuceConnectionFactory(args[2],Integer.parseInt(args[3]));
        factory.afterPropertiesSet();
        try {
            var redis=new StringRedisTemplate(factory);
            var dir=Path.of(args[1]);
            boolean old=args[0].equals("A");
            var cache=new RecCache(redis,new ObjectMapper(),new RecEngineProperties(),new SimpleMeterRegistry()) {
                @Override public void put(Scope key,List<RecommendItem> items,String tag,long changed) {
                    if(old && !Files.exists(dir.resolve("paused"))) {
                        try { Files.createFile(dir.resolve("paused")); }
                        catch(Exception e) { throw new AssertionError(e); }
                        waitFor(dir.resolve("advanced"));
                    }
                    super.put(key,items,tag,changed);
                    assertNotNull(get(key));
                }
            };
            if(old && !Files.exists(dir.resolve("consumer"))) SeenRedis.add(redis,90007L,21L);
            FeedbackCacheProbe.interleave(redis,cache,dir,old);
        } finally {
            factory.destroy();
        }
    }
}
