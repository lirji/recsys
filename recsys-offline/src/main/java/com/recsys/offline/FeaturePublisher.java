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
    static final long MANIFEST_TTL = RETENTION.toSeconds() - 3600;
    private static final DefaultRedisScript<Long> SEAL = new DefaultRedisScript<>("""
            if ARGV[5] == 'publish' then
                local current = redis.call('GET', KEYS[1]) or 'none'
                if current ~= ARGV[1] then return 0 end
            elseif ARGV[5] ~= 'stage' then return 0 end
            if redis.call('EXISTS', KEYS[2]) ~= 0 then return 0 end
            if redis.call('TTL', KEYS[3]) < 86400 then return 0 end
            local now = redis.call('TIME')
            local lifetime = (tonumber(ARGV[4]) - now[1]) * 1000 - math.floor(now[2] / 1000)
            if lifetime <= 0 then return 0 end
            for i = 4, #KEYS do
                if redis.call('PTTL', KEYS[i]) <= lifetime then return 0 end
            end
            redis.call('SET', KEYS[2], ARGV[3], 'EXAT', ARGV[4])
            if ARGV[5] == 'publish' then
                redis.call('SET', KEYS[1], ARGV[2], 'EXAT', ARGV[4])
            end
            return 1
            """, Long.class);
    private final StringRedisTemplate redis;

    FeaturePublisher(StringRedisTemplate redis) { this.redis = redis; }

    /** 不重用失败代。临时数据七天自动回收，清单和指针比数据提前一小时过期。 */
    void publish(FeatureRelease release, String expected, String dataset, long cutoff,
                 DatasetFeaturesJob.Data data) throws Exception {
        seal(release, expected, dataset, cutoff, data, true, null, null);
    }

    /** 仅封存随机新代。脚本不接收线上指针键，后续核验无需更改服务版本。 */
    FeatureRelease stage(String scope, String dataset, long cutoff, DatasetFeaturesJob.Data data) throws Exception {
        var release = new FeatureRelease(scope, java.util.UUID.randomUUID());
        stage(release, dataset, cutoff, data);
        return release;
    }

    /** 持久投影必须先登记随机代号，沿用同一独占写入检查。 */
    void stage(FeatureRelease release, String dataset, long cutoff, DatasetFeaturesJob.Data data) throws Exception {
        seal(release, "", dataset, cutoff, data, false, null, null);
    }

    /** 只复制已验证基代中的未变分区，目标代仍走独占领取与完整封存。 */
    void stageDelta(FeatureRelease target, String dataset, long cutoff, DatasetFeaturesJob.Data data,
                    FeatureRelease base, DatasetFeaturesJob.Data previous) throws Exception {
        require(base.scope().equals(target.scope()) && !base.equals(target) && data.indexes() == null);
        seal(target, "", dataset, cutoff, data, false, base, previous);
    }

    private void seal(FeatureRelease release, String expected, String dataset, long cutoff,
                      DatasetFeaturesJob.Data data, boolean publish,
                      FeatureRelease base, DatasetFeaturesJob.Data previous) throws Exception {
        String claim = release.prefix() + "building";
        require(Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(claim, dataset, RETENTION)));
        Long millis = redis.execute((RedisCallback<Long>) c -> c.serverCommands().time());
        require(millis != null);
        long expires = millis / 1000 + MANIFEST_TTL;
        if (base != null) copyHot(base, release, previous.hot(), data.hot());
        String manifest = process(release, dataset, cutoff, data, true, base);
        // 单机小批次发布时，在同一个脚本内拒绝被逐出、永久或早于清单失效的键。
        var keys = new ArrayList<>(List.of(publish ? release.pointer() : claim, release.manifest(), claim));
        keys.addAll(dataKeys(release, data));
        require(Long.valueOf(1).equals(redis.execute(SEAL, keys, expected, release.id(), manifest,
                Long.toString(expires), publish ? "publish" : "stage")));
    }

    /** 发布与复核共用分区键集合，旧代复核不依赖当前指针。 */
    private static List<String> dataKeys(FeatureRelease release, DatasetFeaturesJob.Data data) {
        var keys = new ArrayList<String>();
        String prefix = release.prefix();
        data.items().keySet().forEach(id -> keys.add(prefix + RedisKeys.itemFeature(id)));
        data.users().keySet().forEach(id -> keys.add(prefix + RedisKeys.userFeature(id)));
        keys.add(prefix + RedisKeys.HOT_RECALL);
        var indexes = data.indexes();
        if (indexes != null) {
            indexes.itemCf().keySet().forEach(id -> keys.add(prefix + RedisKeys.i2i(id)));
            indexes.userCf().keySet().forEach(id -> keys.add(prefix + RedisKeys.u2u(id)));
            indexes.swing().keySet().forEach(id -> keys.add(prefix + RedisKeys.swing(id)));
            keys.addAll(List.of(prefix + RedisKeys.IDF_TERMS, prefix + RedisKeys.IDF_LEXEMES, prefix + RedisKeys.IDF_DOC_COUNT));
        }
        if (data.bandit() != null) keys.add(prefix + RedisKeys.BANDIT_MODEL);
        return keys;
    }

    /** 只读重算和逐字段对照，允许检查仍在服务的旧代，绝不刷新其过期时间。 */
    void verify(FeatureRelease release, String dataset, long cutoff, DatasetFeaturesJob.Data data) throws Exception {
        String manifest = redis.opsForValue().get(release.manifest());
        require(FeatureRelease.validManifest(manifest));
        require(manifest.equals(process(release, dataset, cutoff, data, false, null)));
        // 每页先读清单的剩余毫秒数，后读每个分区。只用只读命令，不续期、不要求脚本写权限。
        var keys = dataKeys(release, data);
        for (int start = 0; start < keys.size(); start += PAGE) {
            var page = keys.subList(start, Math.min(keys.size(), start + PAGE));
            var ttl = redis.executePipelined((RedisCallback<Object>) connection -> {
                var commands = connection.keyCommands();
                commands.pTtl(bytes(release.manifest()));
                for (String key : page) commands.pTtl(bytes(key));
                return null;
            });
            require(ttl.size() == page.size() + 1 && ttl.getFirst() instanceof Long);
            long remaining = (Long) ttl.getFirst();
            // 最后一页检查时也必须覆盖完整的质量窗口，临近失效的旧代只保留原有读取能力。
            require(remaining > ReleaseQuality.TTL * 1000 && remaining <= MANIFEST_TTL * 1000);
            for (int i = 1; i < ttl.size(); i++) require(ttl.get(i) instanceof Long ms && ms > remaining);
        }
        require(manifest.equals(redis.opsForValue().get(release.manifest())));
    }

    /** 只读分批核验删除涉及的固定代键，不扫描整库，也不修改残留数据或有效期。 */
    void verifyAbsences(FeatureRelease release, java.util.stream.Stream<String> suffixes) throws InterruptedException {
        var keys = suffixes.iterator();
        var page = new ArrayList<String>(PAGE);
        while (keys.hasNext()) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            page.clear();
            while (page.size() < PAGE && keys.hasNext()) page.add(release.prefix() + keys.next());
            require(Long.valueOf(0).equals(redis.countExistingKeys(page)));
        }
    }

    private String process(FeatureRelease release, String dataset, long cutoff, DatasetFeaturesJob.Data data,
                           boolean build, FeatureRelease base) throws Exception {
        var hash = MessageDigest.getInstance("SHA-256");
        hashes(release, data.items(), true, hash, build, base);
        hashes(release, data.users(), false, hash, build, base);
        String hot = release.prefix() + RedisKeys.HOT_RECALL;
        var entries = new LinkedHashSet<ZSetOperations.TypedTuple<String>>();
        for (var row : data.hot().entrySet()) {
            entries.add(ZSetOperations.TypedTuple.of(row.getKey().toString(), row.getValue()));
            hash.update(bytes("hot/" + row.getKey() + "/" + row.getValue() + "\n"));
            if (entries.size() == PAGE) flushHot(hot, entries, build && base == null);
        }
        if (!entries.isEmpty()) flushHot(hot, entries, build && base == null);
        require(Long.valueOf(data.hot().size()).equals(redis.opsForZSet().size(hot)));
        require(redis.getExpire(hot) > 0);
        String counts = dataset + "|" + cutoff + "|" + data.rows() + "|" + data.items().size()
                + "|" + data.users().size() + "|" + data.hot().size();
        if (data.indexes() == null) return "v2|" + counts + "|" + HexFormat.of().formatHex(hash.digest());

        var index = data.indexes();
        ranked(release, RedisKeys::i2i, index.itemCf(), hash, build);
        ranked(release, RedisKeys::u2u, index.userCf(), hash, build);
        ranked(release, RedisKeys::swing, index.swing(), hash, build);
        var idf = index.idf();
        dictionary(release, RedisKeys.IDF_LEXEMES, idf.lexemes(), hash, build);
        dictionary(release, RedisKeys.IDF_TERMS, idf.rawTerms(), hash, build);
        String docs = release.prefix() + RedisKeys.IDF_DOC_COUNT;
        if (build) require(Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(docs,
                Integer.toString(idf.totalDocuments()), RETENTION)));
        require(Integer.toString(idf.totalDocuments()).equals(redis.opsForValue().get(docs)) && redis.getExpire(docs) > 0);
        String version = "v3|", extra = "";
        var model = data.bandit();
        if (model != null) {
            String key = release.prefix() + RedisKeys.BANDIT_MODEL;
            if (build) require(Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(key, model.payload(), RETENTION)));
            require(model.payload().equals(redis.opsForValue().get(key)) && redis.getExpire(key) > 0);
            version = "v4|";
            extra = "|" + model.rows() + "|" + model.input() + "|" + model.digest();
            hash.update(bytes(extra));
        }
        String manifest = version + counts + "|" + index.itemCf().size() + "|" + index.userCf().size()
                + "|" + index.swing().size() + "|" + idf.totalDocuments() + "|" + idf.lexemes().size()
                + "|" + idf.rawTerms().size() + extra + "|" + HexFormat.of().formatHex(hash.digest());
        require(FeatureRelease.validManifest(manifest));
        return manifest;
    }

    /** 每个有序集一次写入并设置 TTL。管线返回的基数、分数与有效期必须全部对应。 */
    private void ranked(FeatureRelease release, java.util.function.LongFunction<String> name,
                        Map<Long, Map<Long, Double>> rows, MessageDigest hash, boolean build) {
        var iterator = rows.entrySet().iterator();
        while (iterator.hasNext()) {
            var page = new ArrayList<Map.Entry<String, Map<Long, Double>>>();
            while (iterator.hasNext() && page.size() < PAGE) {
                var row = iterator.next();
                String logical = name.apply(row.getKey());
                hash.update(bytes(logical + "\n"));
                row.getValue().forEach((id, score) -> {
                    require(Double.isFinite(score) && score > 0);
                    hash.update(bytes(id + "=" + score + "\n"));
                });
                page.add(Map.entry(release.prefix() + logical, row.getValue()));
            }
            var results = redis.executePipelined((RedisCallback<Object>) c -> {
                for (var entry : page) {
                    byte[] key = bytes(entry.getKey());
                    if (build) {
                        var args = new ArrayList<byte[]>();
                        args.add(key);
                        args.add(bytes(Long.toString(RETENTION.toSeconds())));
                        entry.getValue().forEach((id, score) -> {
                            args.add(bytes(score.toString()));
                            args.add(bytes(id.toString()));
                        });
                        c.scriptingCommands().eval(bytes("local n=redis.call('ZADD',KEYS[1],unpack(ARGV,2)); "
                                        + "redis.call('EXPIRE',KEYS[1],ARGV[1]); return n"),
                                org.springframework.data.redis.connection.ReturnType.INTEGER, 1, args.toArray(byte[][]::new));
                    }
                    c.keyCommands().ttl(key);
                    c.zSetCommands().zCard(key);
                    c.zSetCommands().zMScore(key, entry.getValue().keySet().stream()
                            .map(id -> bytes(id.toString())).toArray(byte[][]::new));
                }
                return null;
            });
            require(results.size() == page.size() * (build ? 4 : 3));
            int pos = 0;
            for (var entry : page) {
                var expected = entry.getValue();
                if (build) require(Long.valueOf(expected.size()).equals(results.get(pos++)));
                require(results.get(pos++) instanceof Long ttl && ttl > 0);
                require(Long.valueOf(expected.size()).equals(results.get(pos++)));
                require(List.copyOf(expected.values()).equals(results.get(pos++)));
            }
        }
    }

    /** 词典可能大于 Lua 调用栈上限，分页写入、分页比对，另验总字段数防止多余词条。 */
    private void dictionary(FeatureRelease release, String name, Map<String, String> values,
                            MessageDigest hash, boolean build) {
        String key = release.prefix() + name;
        hash.update(bytes(name + "\n"));
        var entries = new java.util.TreeMap<>(values).entrySet().iterator();
        var write = new DefaultRedisScript<Long>("local n=redis.call('HSET',KEYS[1],unpack(ARGV,2)); "
                + "redis.call('EXPIRE',KEYS[1],ARGV[1]); return n", Long.class);
        var fields = redis.<String,String>opsForHash();
        while (entries.hasNext()) {
            var args = new ArrayList<String>();
            args.add(Long.toString(RETENTION.toSeconds()));
            var page = new java.util.LinkedHashMap<String, String>();
            while (entries.hasNext() && page.size() < PAGE) {
                var e = entries.next();
                page.put(e.getKey(), e.getValue());
                args.add(e.getKey());
                args.add(e.getValue());
                hash.update(bytes(e.getKey().length() + ":" + e.getKey() + "=" + e.getValue() + "\n"));
            }
            if (build) require(Long.valueOf(page.size()).equals(redis.execute(write, List.of(key), args.toArray())));
            require(List.copyOf(page.values()).equals(fields.multiGet(key, page.keySet())));
        }
        require(Long.valueOf(values.size()).equals(fields.size(key)) && redis.getExpire(key) > 0);
    }

    /** 基代哈希按原有字段排序参与清单摘要，不信任单独的 Redis 清单。 */
    Map<Long, DatasetFeaturesJob.Stats> frozen(FeatureRelease base, Map<Long,Integer> counts, boolean item) {
        var result = new java.util.TreeMap<Long, DatasetFeaturesJob.Stats>();
        var ids = counts.keySet().iterator();
        while (ids.hasNext()) {
            var page = new ArrayList<Long>();
            while (ids.hasNext() && page.size() < PAGE) page.add(ids.next());
            var values = redis.executePipelined((RedisCallback<Object>) connection -> {
                for (long id : page) connection.hashCommands().hGetAll(bytes(base.prefix()
                        + (item ? RedisKeys.itemFeature(id) : RedisKeys.userFeature(id))));
                return null;
            });
            require(values.size() == page.size());
            for (int i = 0; i < page.size(); i++) {
                long id = page.get(i);
                require(values.get(i) instanceof Map<?,?> fields && !fields.isEmpty());
                var fields = new java.util.TreeMap<String,String>();
                ((Map<?,?>) values.get(i)).forEach((k,v) -> fields.put((String) k, (String) v));
                result.put(id, DatasetFeaturesJob.Stats.frozen(counts.get(id), fields));
            }
        }
        return result;
    }

    // COPY 不覆盖同名键，复制与设置新代寿命在同一脚本内完成，绝不续期基代。
    private static final String COPY = """
            if redis.call('COPY',KEYS[1],KEYS[2]) ~= 1 then return 0 end
            return redis.call('EXPIRE',KEYS[2],ARGV[1])
            """;

    /** 热榜先复制，再按分数差异分批删除或替换，封存前仍逐项对照分数和基数。 */
    private void copyHot(FeatureRelease base, FeatureRelease target, Map<Long,Double> previous, Map<Long,Double> current) {
        String key = target.prefix() + RedisKeys.HOT_RECALL;
        require(Long.valueOf(1).equals(redis.execute(new DefaultRedisScript<>(COPY, Long.class),
                List.of(base.prefix() + RedisKeys.HOT_RECALL, key), Long.toString(RETENTION.toSeconds()))));
        // 新成员必须先加入，避免移除最后一个旧成员时 Redis 删除键并丢失有效期。
        var ids = new LinkedHashSet<>(current.keySet());
        ids.addAll(previous.keySet());
        var changed = ids.stream().filter(id -> !java.util.Objects.equals(previous.get(id), current.get(id))).iterator();
        var patch = new DefaultRedisScript<Long>("""
                if redis.call('TTL',KEYS[1]) <= 0 then return 0 end
                for i=1,#ARGV,2 do
                    if ARGV[i+1] == '' then redis.call('ZREM',KEYS[1],ARGV[i])
                    else redis.call('ZADD',KEYS[1],ARGV[i+1],ARGV[i]) end
                end
                return 1
                """, Long.class);
        while (changed.hasNext()) {
            var args = new ArrayList<String>();
            while (args.size() < PAGE * 2 && changed.hasNext()) {
                long id = changed.next();
                args.add(Long.toString(id));
                args.add(current.containsKey(id) ? current.get(id).toString() : "");
            }
            require(Long.valueOf(1).equals(redis.execute(patch, List.of(key), args.toArray())));
        }
    }

    /** 每页同时回读，不将短写、旧字段或丢失的过期时间当作完成。 */
    private void hashes(FeatureRelease release, Map<Long, DatasetFeaturesJob.Stats> rows,
                       boolean item, MessageDigest hash, boolean build, FeatureRelease base) {
        int max = rows.values().stream().mapToInt(DatasetFeaturesJob.Stats::count).max().orElseThrow();
        var iterator = rows.entrySet().iterator();
        while (iterator.hasNext()) {
            var page = new ArrayList<Map.Entry<String, Map<String, String>>>();
            var copies = new java.util.HashMap<String,String>();
            while (iterator.hasNext() && page.size() < PAGE) {
                var row = iterator.next();
                String key = item ? RedisKeys.itemFeature(row.getKey()) : RedisKeys.userFeature(row.getKey());
                var fields = row.getValue().features(max, item);
                hash.update(bytes(key + "\n"));
                fields.forEach((k, v) -> hash.update(bytes(k.length() + ":" + k + "=" + v + "\n")));
                page.add(Map.entry(release.prefix() + key, fields));
                if (build && row.getValue().copied()) {
                    require(base != null);
                    copies.put(release.prefix() + key, base.prefix() + key);
                }
            }
            var results = redis.executePipelined((RedisCallback<Object>) connection -> {
                for (var entry : page) {
                    byte[] key = bytes(entry.getKey());
                    if (copies.containsKey(entry.getKey())) {
                        connection.scriptingCommands().eval(bytes(COPY),
                                org.springframework.data.redis.connection.ReturnType.INTEGER, 2,
                                bytes(copies.get(entry.getKey())), key, bytes(Long.toString(RETENTION.toSeconds())));
                    } else if (build) {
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
