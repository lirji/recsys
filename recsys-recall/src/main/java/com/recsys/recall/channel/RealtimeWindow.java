package com.recsys.recall.channel;

import com.recsys.common.error.ErrorCode;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/** 严格读取时，每次召回只允许一份实时投影。另一通道跨窗时走离线，不重试新窗。 */
public final class RealtimeWindow {
    private final AtomicReference<String> selected = new AtomicReference<>();
    // 同一条 Redis 命令取得版本和有限结果。不能先查版本，再读已经换代的键。
    private static final DefaultRedisScript<List> READ = new DefaultRedisScript<>("""
            local v = redis.call('HMGET', KEYS[1], 'identity', 'end', 'digest', 'expires')
            if v[1] ~= ARGV[1] or not v[2] or not v[3] or not v[4] then return {} end
            if redis.call('PEXPIRETIME', KEYS[2]) ~= tonumber(v[4]) then return {} end
            local limit = tonumber(ARGV[2])
            local data
            if limit > 0 then
              data = redis.call('ZREVRANGE', KEYS[2], 0, limit-1, 'WITHSCORES')
            else
              if redis.call('HLEN', KEYS[2]) > 1000 then return {} end
              data = redis.call('HGETALL', KEYS[2])
            end
            table.insert(data, 1, v[1] .. ':' .. v[2] .. ':' .. v[3])
            return data
            """, List.class);

    static String check(String namespace, String identity) {
        if (!identity.isEmpty() && (namespace == null || namespace.isBlank() || !identity.matches("[a-f0-9]{64}")))
            throw new IllegalArgumentException(ErrorCode.VALIDATION_FAILED.displayMessage());
        return identity;
    }

    @SuppressWarnings("unchecked")
    List<String> read(StringRedisTemplate redis, String namespace, String identity, String key, int limit) {
        List<String> values = redis.execute(READ, List.of(namespace + ":control", key), identity, Integer.toString(limit));
        if (values == null || values.isEmpty()) return List.of();
        String version = values.getFirst();
        String prior = selected.compareAndExchange(null, version);
        if (prior != null && !prior.equals(version)) return List.of();
        return values.subList(1, values.size());
    }
}
