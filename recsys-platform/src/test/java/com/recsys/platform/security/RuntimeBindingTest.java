package com.recsys.platform.security;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import static org.junit.jupiter.api.Assertions.*;

/** 用独立 Spring 环境核对 Compose 变量、导入配置与启动参数冲突，不连接共享配置中心。 */
class RuntimeBindingTest {
    @Test void deploymentOverridesImportedValuesAndCommandLineWins() {
        var env = new StandardEnvironment();
        var sources = env.getPropertySources();
        sources.remove("systemProperties");
        sources.replace("systemEnvironment", new SystemEnvironmentPropertySource("systemEnvironment", Map.ofEntries(
                Map.entry("RECSYS_CONSOLE_EXPERIENCE_GATEWAYBATCHESPERMINUTE", "7"),
                Map.entry("RECSYS_CONSOLE_EXPERIENCE_SEND", "false"),
                Map.entry("RECSYS_CONSOLE_EXPERIMENTCONTEXT_ENABLED", "true"),
                Map.entry("RECSYS_CONSOLE_OBSERVATION_TEMPOURL", "http://tempo.test"),
                Map.entry("RECSYS_EXPERIMENT_VERSIONS_ENABLED", "true"),
                Map.entry("RECSYS_CACHE_RESULTENABLED", "false"),
                Map.entry("RECSYS_RANK_EVIDENCEENABLED", "true"),
                Map.entry("AUTHZ_CLIENT_SERVERURL", "http://auth.test"),
                Map.entry("AD_CATALOG_STRICT_HEADERS", "true"))));
        sources.addLast(new MapPropertySource("imported", Map.of(
                "recsys.console.experience.send", "true",
                "recsys.console.experience.gateway-batches-per-minute", "0",
                "recsys.experiment.versions.enabled", "false",
                "recsys.ad.catalog.strict-headers", "${AD_CATALOG_STRICT_HEADERS:false}")));
        ConfigurationPropertySources.attach(env);
        var binder = Binder.get(env);
        assertEquals("7", env.resolveRequiredPlaceholders("${recsys.console.experience.gateway-batches-per-minute:0}"));
        assertEquals("true", env.resolveRequiredPlaceholders("${AD_CATALOG_STRICT_HEADERS:false}"));
        assertEquals("true", env.getProperty("recsys.ad.catalog.strict-headers"));
        assertEquals("false", env.getProperty("recsys.console.experience.send"));
        assertEquals("true", env.getProperty("recsys.console.experiment-context.enabled"));
        assertEquals("true", env.getProperty("recsys.experiment.versions.enabled"));
        assertEquals("http://tempo.test", binder.bind("recsys.console.observation.tempo-url", String.class).get());
        assertEquals("http://auth.test", binder.bind("authz.client.server-url", String.class).get());
        assertFalse(binder.bind("recsys.cache.result-enabled", Boolean.class).get());
        assertTrue(binder.bind("recsys.rank.evidence-enabled", Boolean.class).get());
        sources.addFirst(new MapPropertySource("commandLineArgs", Map.of(
                "recsys.experiment.versions.enabled", "false",
                "recsys.console.experience.gateway-batches-per-minute", "bad")));
        assertEquals("false", env.getProperty("recsys.experiment.versions.enabled"));
        assertThrows(BindException.class, () -> Binder.get(env).bind(
                "recsys.console.experience.gateway-batches-per-minute", Integer.class));
    }
}
