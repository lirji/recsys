package com.recsys.recengine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.common.error.ErrorCode;
import com.recsys.platform.web.PublicHttpException;
import java.io.IOException;
import java.time.Clock;
import java.util.*;

/** 单实例有界短期历史。只保存序列化后的脱敏输出，不缓存授权结论和原始请求。 */
final class DiagnosticHistory {
    private record Entry(String owner, String mode, String revision, long expiry, byte[] response) {}
    private final Map<UUID, Entry> entries = new LinkedHashMap<>();
    private final Clock clock;
    private static final ObjectMapper JSON = new ObjectMapper();

    DiagnosticHistory(Clock clock) { this.clock = clock; }

    synchronized void save(DiagnosticAccess.Grant grant, DiagnosticComparisons.Batch result) {
        try {
            byte[] bytes = JSON.writeValueAsBytes(result);
            if (bytes.length > 128 * 1024) throw new PublicHttpException(ErrorCode.SERVICE_UNAVAILABLE);
            expire();
            if (entries.size() >= 64) entries.remove(entries.keySet().iterator().next());
            entries.put(result.batchId(), new Entry(grant.owner(),result.mode(),result.revision(),
                    clock.millis() + 300_000, bytes));
        } catch (IOException failure) {
            throw new PublicHttpException(ErrorCode.SERVICE_UNAVAILABLE);
        }
    }

    synchronized JsonNode get(DiagnosticAccess.Grant grant, UUID id) {
        expire();
        Entry entry = entries.get(id);
        if (entry == null || !entry.owner.equals(grant.owner())
                || !entry.revision.equals(grant.capabilities().revision())
                || grant.capabilities().options().stream().noneMatch(o -> o.mode().equals(entry.mode)))
            throw new PublicHttpException(ErrorCode.NOT_FOUND);
        try {
            return JSON.readTree(entry.response);
        } catch (IOException failure) {
            throw new PublicHttpException(ErrorCode.SERVICE_UNAVAILABLE);
        }
    }

    private void expire() {
        long now = clock.millis();
        entries.values().removeIf(e -> e.expiry <= now);
    }
}
