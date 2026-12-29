package com.recsys.offline;

import com.recsys.common.constant.FeatureRelease;
import com.recsys.common.constant.RedisKeys;
import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.List;

/** 单机隔离 Redis 发布器。新代逐页写回校验，旧代始终可读；发布先决条件由 Redis 原子判断。 */
final class FeaturePublisher {
    private static final int PAGE = 128;
    private static final Duration RETENTION = Duration.ofDays(7);
    private static final DefaultRedisScript<Long> PUBLISH = new DefaultRedisScript<>("""
            local current = redis.call('GET', KEYS[1]) or 'none'
            if current ~= ARGV[1] or redis.call('EXISTS', KEYS[2]) ~= 0 then return 0 end
            if redis.call('TTL', KEYS[3]) < 86400 then return 0 end
            redis.call('SET', KEYS[2], ARGV[3], 'EXAT', ARGV[4])
            redis.call('SET', KEYS[1], ARGV[2], 'EXAT', ARGV[4])
            return 1
            """, Long.class);
    private final StringRedisTemplate redis;

    FeaturePublisher(StringRedisTemplate redis) { this.redis = redis; }

    /** 不重用失败代。临时数据七天自动回收，清单和指针比数据提前一小时过期。 */
    void publish(FeatureRelease release, String expected, String dataset, long cutoff,
                 DatasetFeaturesJob.Data data) throws Exception {
        String claim = release.prefix() + "building";
        require(Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(claim, dataset, RETENTION)));
        Long millis = redis.execute((RedisCallback<Long>) c -> c.serverCommands().time());
        require(millis != null);
        long expires = millis / 1000 + RETENTION.toSeconds() - 3600;
        String manifest = process(release, dataset, cutoff, data, true);
        require(Long.valueOf(1).equals(redis.execute(PUBLISH,
                List.of(release.pointer(), release.manifest(), claim), expected, release.id(), manifest, Long.toString(expires))));
    }

    /** 只读重算和逐字段对照，允许检查仍在服务的旧代，绝不刷新其过期时间。 */
    void verify(FeatureRelease release, String dataset, long cutoff, DatasetFeaturesJob.Data data) throws Exception {
        String manifest = redis.opsForValue().get(release.manifest());
        require(FeatureRelease.validManifest(manifest));
        require(manifest.equals(process(release, dataset, cutoff, data, false)));
        require(manifest.equals(redis.opsForValue().get(release.manifest())));
    }

    private String process(FeatureRelease release, String dataset, long cutoff, DatasetFeaturesJob.Data data,
                           boolean build) throws Exception {
        var hash = MessageDigest.getInstance("SHA-256");
        hashes(release, data.items(), true, hash, build);
        hashes(release, data.users(), false, hash, build);
        String hot = release.prefix() + RedisKeys.HOT_RECALL;
        var entries = new LinkedHashSet<ZSetOperations.TypedTuple<String>>();
        for (var row : data.hot().entrySet()) {
            entries.add(ZSetOperations.TypedTuple.of(row.getKey().toString(), row.getValue()));
            hash.update(bytes("hot/" + row.getKey() + "/" + row.getValue() + "\n"));
            if (entries.size() == PAGE) flushHot(hot, entries, build);
        }
        if (!entries.isEmpty()) flushHot(hot, entries, build);
        require(Long.valueOf(data.hot().size()).equals(redis.opsForZSet().size(hot)));
        require(redis.getExpire(hot) > 0);
        return "v2|" + dataset + "|" + cutoff + "|" + data.rows() + "|" + data.items().size()
                + "|" + data.users().size() + "|" + data.hot().size() + "|" + HexFormat.of().formatHex(hash.digest());
    }

    /** 每页同时回读，不将短写、旧字段或丢失的过期时间当作完成。 */
    private void hashes(FeatureRelease release, Map<Long, DatasetFeaturesJob.Stats> rows,
                       boolean item, MessageDigest hash, boolean build) {
        int max = rows.values().stream().mapToInt(DatasetFeaturesJob.Stats::count).max().orElseThrow();
        var iterator = rows.entrySet().iterator();
        while (iterator.hasNext()) {
            var page = new ArrayList<Map.Entry<String, Map<String, String>>>();
            while (iterator.hasNext() && page.size() < PAGE) {
                var row = iterator.next();
                String key = item ? RedisKeys.itemFeature(row.getKey()) : RedisKeys.userFeature(row.getKey());
                var fields = row.getValue().features(max, item);
                hash.update(bytes(key + "\n"));
                fields.forEach((k, v) -> hash.update(bytes(k.length() + ":" + k + "=" + v + "\n")));
                page.add(Map.entry(release.prefix() + key, fields));
            }
            var results = redis.executePipelined((RedisCallback<Object>) connection -> {
                for (var entry : page) {
                    byte[] key = bytes(entry.getKey());
                    if (build) {
                        var args = new ArrayList<byte[]>();
                        args.add(key);
                        args.add(bytes(Long.toString(RETENTION.toSeconds())));
                        entry.getValue().forEach((field, value) -> {
                            args.add(bytes(field));
                            args.add(bytes(value));
                        });
                        // 数据与 TTL 同时生效，进程断开时不会遗留无期限的临时键。
                        connection.scriptingCommands().eval(bytes(
                                "redis.call('HSET',KEYS[1],unpack(ARGV,2)); return redis.call('EXPIRE',KEYS[1],ARGV[1])"),
                                org.springframework.data.redis.connection.ReturnType.INTEGER, 1, args.toArray(byte[][]::new));
                    }
                    connection.keyCommands().ttl(key);
                    connection.hashCommands().hGetAll(key);
                }
                return null;
            });
            var read = results.stream().filter(Map.class::isInstance).toList();
            require(read.size() == page.size());
            require(results.size() == page.size() * (build ? 3 : 2));
            require(results.stream().filter(Number.class::isInstance).map(Number.class::cast)
                    .filter(n -> n.longValue() > 0).count() == results.size() - page.size());
            for (int i = 0; i < page.size(); i++) require(page.get(i).getValue().equals(read.get(i)));
        }
    }

    private void flushHot(String key, LinkedHashSet<ZSetOperations.TypedTuple<String>> entries, boolean build) {
        if (build) {
            var args = new ArrayList<String>();
            args.add(Long.toString(RETENTION.toSeconds()));
            entries.forEach(entry -> {
                args.add(entry.getScore().toString());
                args.add(entry.getValue());
            });
            var insert = new DefaultRedisScript<Long>("""
                    local n = redis.call('ZADD',KEYS[1],unpack(ARGV,2))
                    redis.call('EXPIRE',KEYS[1],ARGV[1])
                    return n
                    """, Long.class);
            require(Long.valueOf(entries.size()).equals(redis.execute(insert, List.of(key), args.toArray())));
        }
        var values = entries.stream().map(ZSetOperations.TypedTuple::getValue).toArray(String[]::new);
        require(entries.stream().map(ZSetOperations.TypedTuple::getScore).toList()
                .equals(redis.opsForZSet().score(key, (Object[]) values)));
        entries.clear();
    }

    private static byte[] bytes(String text) { return text.getBytes(StandardCharsets.UTF_8); }

    private static void require(boolean valid) {
        if (!valid) throw new PublicErrorException(ErrorCode.JOB_STATUS_INVALID);
    }
}
