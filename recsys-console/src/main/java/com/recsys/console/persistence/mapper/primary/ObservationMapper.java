package com.recsys.console.persistence.mapper.primary;

import java.util.List;
import java.util.UUID;

/** 控制台主源。所有查询显式要求可信环境和组织，授权范围在分页之前应用。 */
public interface ObservationMapper {
    record TraceIndex(long startNs, long endNs, String rootId, String manifest) {}
    record Release(long atMs, String version) {}
    record Slo(long fromMs, long toMs, double target, long eligible, long good) {}
    record Row(String incidentId, String checkKey, String source, String severity,
               String state, long openedAt, long lastSeenAt, String assignee, String assigneeLabel, String version) {}
    record Entry(long atMs, String action, String actorLabel) {}
    record Duty(String memberId, String actor, String label) {}
    record Command(UUID commandId, String incidentId, String actor, String action,
                   String expectedVersion, String assigneeId, String state, String version) {}
    record EventLog(long atMs, String service, String level, String summaryCode, String traceId) {}

    int audit(String scope, String actor, String operation, String resource, UUID command,
              String before, String after, String decision);
    boolean ready(String scope, String source, String resource);
    TraceIndex trace(String scope, String id);
    List<Release> baseline(String scope, String service, long start);
    List<Release> releases(String scope, String service, long start, long end);
    Slo slo(String scope, String service, String metric, long start, long end, double coverage);

    int ensureCursor(String scope, String key);
    long lockCursor(String scope, String key);
    int advance(String scope, String key, long slot);
    int signal(String scope, String key, long slot, long time, String status);
    Row active(String scope, String key);
    int open(String scope, Row row);
    int observe(String scope, String id, long time, String severity, String version);
    int append(String scope, String id, long time, String action, String label, UUID command);
    List<Row> search(String scope, List<String> keys, String source, String state, Long start, Long end);
    Row incident(String scope, String id);
    List<Duty> duty(String scope, String key);
    List<Entry> timeline(String scope, String id);
    List<EventLog> logs(String scope, String id, long start, long end, String trace);

    int reserve(String scope, Command cmd);
    Command command(String scope, UUID commandId);
    int mutate(String scope, String id, String expected, String next, String state, String actor, String label);
    int finish(String scope, UUID command, String state, String version);
}
