package com.recsys.console.observation;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.common.error.ErrorCode;
import com.recsys.console.persistence.mapper.primary.ObservationMapper.Row;
import com.recsys.platform.web.PublicHttpException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.*;
import static com.recsys.console.observation.ObservationGuard.*;

/** 三个限时槽按可信主体隔离。快照只保存原始顺序的事件号与版本，不保留日志或处置人。 */
@Component
@ConditionalOnProperty(name="recsys.console.observation.incidents", havingValue="true")
class IncidentPages {
    static final int LIMIT = 20;

    record Query(String scope, String actor, List<String> keys, String source, String state, Long start, Long end) {}
    record Reference(String id, String version) {}
    record Snapshot(List<String> tokens, Query query, List<Reference> entries) {}
    record Page(List<Reference> entries, String nextCursor) {}

    private final StringRedisTemplate redis;
    private final ObjectMapper json;

    IncidentPages(StringRedisTemplate redis, ObjectMapper json) {
        this.redis = redis;
        this.json = json;
    }

    private static String key(Query query, int slot) {
        try {
            var digest = MessageDigest.getInstance("SHA-256").digest(query.actor().getBytes(StandardCharsets.UTF_8));
            return "recsys:incidents:" + query.scope() + ":" + HexFormat.of().formatHex(digest) + ":" + slot;
        } catch (NoSuchAlgorithmException impossible) {
            throw unavailable();
        }
    }

    /** 首屏先限范围再取成员集。超限拒绝而不返回伪末页。 */
    Page create(Query query, List<Row> rows) {
        if (rows.size()>5000) throw new PublicHttpException(ErrorCode.TOO_MANY_REQUESTS);
        var refs = rows.stream().map(r -> new Reference(r.incidentId(),r.version())).toList();
        if (refs.size() <= LIMIT) return new Page(refs,null);
        List<String> tokens = new ArrayList<>();
        for (int i=LIMIT; i<refs.size(); i+=LIMIT) tokens.add(UUID.randomUUID().toString());
        Snapshot snapshot = new Snapshot(tokens,query,refs);
        String payload;
        try {
            payload = json.writeValueAsString(snapshot);
        } catch (JsonProcessingException e) {
            throw unavailable();
        }
        for (int slot=0; slot<3; slot++) {
            if (Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(key(query,slot),payload,Duration.ofMinutes(5)))) {
                return page(snapshot,slot,0);
            }
        }
        throw new PublicHttpException(ErrorCode.TOO_MANY_REQUESTS);
    }

    Page open(Query query, String cursor) {
        input(cursor.matches("[0-2]:[a-f0-9-]{36}"));
        var parts = cursor.split(":");
        int slot = Integer.parseInt(parts[0]);
        String raw = redis.opsForValue().get(key(query,slot));
        if (raw == null) throw new PublicHttpException(ErrorCode.CONFLICT);
        try {
            Snapshot snapshot = json.readValue(raw,Snapshot.class);
            int index = LIMIT * (snapshot.tokens().indexOf(parts[1])+1);
            if (!snapshot.query().equals(query) || index<=0 || index>=snapshot.entries().size()) {
                throw new PublicHttpException(ErrorCode.CONFLICT);
            }
            return page(snapshot,slot,index);
        } catch (JsonProcessingException e) {
            throw unavailable();
        }
    }

    private static Page page(Snapshot snapshot, int slot, int index) {
        int until = Math.min(index+LIMIT,snapshot.entries().size());
        String next = until == snapshot.entries().size() ? null : slot + ":" + snapshot.tokens().get(until/LIMIT-1);
        return new Page(snapshot.entries().subList(index,until),next);
    }
}
