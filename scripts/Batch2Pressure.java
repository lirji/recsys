package com.recsys.recengine;

import com.recsys.ad.AdLane;
import com.recsys.recengine.content.ContentGateway;
import java.nio.file.*;
import java.util.concurrent.*;
import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 仅临时演练目录加载。唯一控制端为该轮私有文件，不接收任何网络故障指令。 */
@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(name="rank.rehearsal",havingValue="true")
public class Batch2Pressure {
    private static Path file(String marker) {
        return Path.of(System.getenv("FAULT_DIR"),System.getenv("RECSYS_EXPERIMENT_VERSIONS_INSTANCE")+"-"+marker);
    }

    @Bean
    static BeanPostProcessor slowHydration() {
        return new BeanPostProcessor() {
            @Override public Object postProcessAfterInitialization(Object bean,String name) {
                if (!(bean instanceof ContentGateway)) return bean;
                var proxy=new ProxyFactory(bean);
                proxy.addAdvice((MethodInterceptor) call -> {
                    if (Files.exists(file("slow"))) {
                        Files.writeString(file("waited"),"1",StandardOpenOption.CREATE,StandardOpenOption.APPEND);
                        Thread.sleep(350);
                    }
                    return call.proceed();
                });
                return proxy.getProxy();
            }
        };
    }

    /** 每条占用都有截止时限。第五次任务必须真正遭拒才记录触发，不执行任何投放。 */
    @Bean
    ApplicationRunner saturate(FeedOrchestrator feed) {
        return args -> {
            var field=FeedOrchestrator.class.getDeclaredField("adPool");
            field.setAccessible(true);
            var lane=(AdLane)field.get(feed);
            Thread.startVirtualThread(() -> {
                try {
                    long deadline=System.nanoTime()+TimeUnit.MINUTES.toNanos(15);
                    while (!Files.exists(file("fill")) && System.nanoTime()<deadline) Thread.sleep(100);
                    if (System.nanoTime()>=deadline) return;
                    var entered=new CountDownLatch(4);
                    var release=new CountDownLatch(1);
                    var jobs=new java.util.ArrayList<CompletableFuture<Boolean>>();
                    try {
                        for (int i=1;i<=4;i++) jobs.add(lane.submit(i,()->{
                            entered.countDown();
                            try {return release.await(30,TimeUnit.SECONDS);}
                            catch (InterruptedException e) {Thread.currentThread().interrupt();return false;}
                        }));
                        if (!entered.await(5,TimeUnit.SECONDS)) return;
                        try {
                            lane.submit(5,()->true);
                            return;
                        } catch (RejectedExecutionException expected) {
                            Files.createFile(file("rejected"));
                        }
                        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(20);
                        while (Files.exists(file("fill")) && System.nanoTime()<end) Thread.sleep(50);
                    } finally { release.countDown(); }
                    for (var job:jobs) if (!job.get(3,TimeUnit.SECONDS)) return;
                    if (lane.submit(5,()->true).get(3,TimeUnit.SECONDS)) Files.createFile(file("available"));
                } catch (Exception error) {
                    System.err.println("广告池演练中断 "+error.getClass().getSimpleName());
                }
            });
        };
    }
}
