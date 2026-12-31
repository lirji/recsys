package com.recsys.recall;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.FileSystemResource;

import java.util.HashMap;
import static org.junit.jupiter.api.Assertions.*;

/** 直接用覆盖文件里的环境变量走 Spring 绑定，避免配置名拼错后回到默认读取路径。 */
@Tag("recall-resilience")
class HotReadComposeTest {
    @Test void bindsHotReadOverlay() {
        var yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new FileSystemResource("../docker/compose.hot-read.yml"));
        var variables = new HashMap<String, Object>();
        String prefix = "services.rec-engine.environment.";
        yaml.getObject().forEach((key, value) -> {
            if (key.toString().startsWith(prefix)) variables.put(key.toString().substring(prefix.length()), value);
        });
        var environment = new StandardEnvironment();
        var sources = environment.getPropertySources();
        sources.remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        String name = StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME;
        sources.replace(name, new SystemEnvironmentPropertySource(name, variables));
        var properties = Binder.get(environment).bind("recsys.recall", RecallProperties.class).get();
        var budget = properties.getCacheBudget();
        assertTrue(properties.getParallel().isEnabled());
        assertTrue(budget.isShareHot());
        assertTrue(budget.isTimedRefresh());
        assertTrue(budget.isRejectUnavailableFeed());
        assertEquals(1000, budget.getSnapshotTtlMs());
        assertEquals(600, budget.getRefreshAheadMs());
    }
}
