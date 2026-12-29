package com.recsys.console.observation;

import org.springframework.boot.context.properties.ConfigurationProperties;
import java.util.List;
import java.util.Map;

/** 各入口独立开关。检查键、日志字典、PromQL 与 Tempo 目标只接受受控部署配置。 */
@ConfigurationProperties("recsys.console.observation")
public record ObservationSettings(boolean traces, boolean series, boolean incidents, boolean actions,
                                  boolean logs, boolean collect, String tempoUrl, List<String> checks,
                                  Map<String,String> summaries, Map<String,String> queries) {
    public ObservationSettings {
        checks = checks == null ? List.of() : List.copyOf(checks);
        summaries = summaries == null ? Map.of() : Map.copyOf(summaries);
        queries = queries == null ? Map.of() : Map.copyOf(queries);
        if (checks.size() > 32 || checks.stream().distinct().count() != checks.size()
                || checks.stream().anyMatch(k -> !k.matches("service(:[A-Za-z0-9_.-]{1,96})?|data-quality|latency"))) {
            throw new IllegalArgumentException("无效的诊断检查键");
        }
    }
}
