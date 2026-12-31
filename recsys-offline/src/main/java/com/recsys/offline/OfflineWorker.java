package com.recsys.offline;

import com.xxl.job.core.executor.impl.XxlJobSpringExecutor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.core.env.Environment;

import java.net.URI;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;

import static com.recsys.offline.ReleaseAuditPlan.require;

/** 只在独立 worker 上下文显式加载，不参与通常的包扫描。 */
@Import(DatasetPipelineHandler.class)
public final class OfflineWorker implements ApplicationListener<ContextClosedEvent> {
    private final CountDownLatch shutdown = new CountDownLatch(1);

    /** 只能接入受信调度中心。无测试口令、默认端口、默认注册名或默认管理端。 */
    @Bean
    XxlJobSpringExecutor executor(Environment env) {
        var admin = URI.create(env.getRequiredProperty("XXL_JOB_ADMIN"));
        String token = env.getRequiredProperty("XXL_JOB_ACCESS_TOKEN");
        String app = env.getRequiredProperty("XXL_JOB_APP");
        String ip = env.getRequiredProperty("XXL_JOB_IP");
        int port = env.getRequiredProperty("XXL_JOB_PORT",Integer.class);
        String log = env.getRequiredProperty("XXL_JOB_LOG_DIR");
        require(admin.getHost()!=null && admin.getUserInfo()==null && admin.getRawQuery()==null
                && admin.getFragment()==null && ("https".equals(admin.getScheme()) || "http".equals(admin.getScheme()))
                && token.length()>=24 && token.matches("[!-~]+") && app.matches("[a-zA-Z0-9_-]{1,64}")
                && ip.matches("[a-zA-Z0-9.-]{1,128}") && port>=1024 && port<=65535 && Path.of(log).isAbsolute());
        var executor = new XxlJobSpringExecutor();
        executor.setEnabled(true);
        executor.setAdminAddresses(admin.toString());
        executor.setAppname(app);
        executor.setAccessToken(token);
        executor.setIp(ip);
        executor.setPort(port);
        executor.setTimeout(5);
        executor.setLogPath(log);
        executor.setLogRetentionDays(14);
        return executor;
    }

    void awaitTermination() {
        try { shutdown.await(); }
        catch (InterruptedException failure) { Thread.currentThread().interrupt(); }
    }

    /** 容器关闭时释放前台等待，执行器自身负责停止接收任务与回调线程。 */
    @Override public void onApplicationEvent(ContextClosedEvent event) { shutdown.countDown(); }
}
