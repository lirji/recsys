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
class CandidateMultiInstanceIT {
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
            var a=worker(redis,"A");
            try {
                var b=worker(redis,"B");
                try {
                    for(var proc:List.of(a,b)) {
                        assertTrue(proc.waitFor(55,TimeUnit.SECONDS));
                        assertFalse(Files.exists(dir.resolve("stale")),"最终签发前已换代仍返回刚看过的物品");
                        var role=proc==a?"A":"B";
                        assertEquals(0,proc.exitValue(),()->"子进程 "+role+" 失败");
                    }
                    var left=Files.readAllLines(dir.resolve("A.ids"));
                    var right=Files.readAllLines(dir.resolve("B.ids"));
                    assertEquals(84,left.size());
                    assertEquals(84,right.size());
                    assertEquals(168,java.util.stream.Stream.concat(left.stream(),right.stream()).distinct().count());
                } finally {
                    if(b.isAlive()) b.destroyForcibly().waitFor();
                }
            } finally {
                if(a.isAlive()) a.destroyForcibly().waitFor();
            }
        }
    }

    private Process worker(GenericContainer<?> redis,String role) throws Exception {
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
            if(old) SeenRedis.add(redis,90007L,21L);
            FeedbackCacheProbe.interleave(redis,cache,dir,old);
        } finally {
            factory.destroy();
        }
    }
}
