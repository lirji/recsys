package com.recsys.offline;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.persistence.mapper.primary.AdCvrInputMapper;
import com.recsys.offline.persistence.mapper.primary.AdCvrInputMapper.Event;
import com.recsys.offline.persistence.model.AdEventSource;
import com.recsys.rank.FeatureAssembler;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.ApplicationArguments;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;

/** 将获批的点击时特征、可见时间与数据库逐行绑定。没有当时证据时绝不回读当前特征。 */
@Component
final class FrozenAdCvrSamples {
    /** 导出端与消费端共用同一严格的时间格式和反序列化规则。 */
    static final ObjectMapper JSON = new ObjectMapper().registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    record Feature(String version, Instant effectiveAt, Instant availableAt, long itemId, String category,
                   List<Double> dense) {
        boolean valid(Instant at) {
            return present(version) && effectiveAt != null && !effectiveAt.isAfter(at)
                    && availableAt != null && !availableAt.isAfter(at) && itemId > 0
                    && present(category) && category.chars().noneMatch(Character::isISOControl)
                    && dense != null && dense.size() == FeatureAssembler.dim()
                    && dense.stream().allMatch(x -> x != null && Float.isFinite(x.floatValue()));
        }
    }
    record Row(long id, String kind, String requestId, Long userId, Long adId, Instant at, Instant visibleAt,
               Feature feature) {}
    record Window(String source, String sourceId, String snapshotId, String zone, Instant start, Instant split,
                  Instant cutoff, Instant watermark, int horizonSeconds, List<String> gaps) {}
    record Snapshot(int schemaVersion, String mode, String approvalRef, Window window, List<String> featureOrder,
                    List<Row> events) {}
    private record Key(long user, String request, long ad) {}

    private final TransactionTemplate read;
    private final AdCvrInputMapper mapper;

    FrozenAdCvrSamples(@Qualifier("dataSource") DataSource primary, AdCvrInputMapper mapper) {
        this.mapper = mapper;
        read = new TransactionTemplate(new DataSourceTransactionManager(primary));
        read.setReadOnly(true);
        read.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        read.setTimeout(120);
    }

    /** 限定单个快照的资源预算，失败后只能用同一摘要重跑或使用新输出目录。 */
    void generate(ApplicationArguments args, AdEventSource source) throws Exception {
        String file = JobArguments.text(args, "cvr-snapshot", null);
        String target = JobArguments.text(args, "cvr-output", null);
        String pin = JobArguments.text(args, "cvr-snapshot-sha256", null);
        int batch = JobArguments.integer(args, "cvr-batch", 1000);
        require(present(file) && present(target) && batch > 0 && batch <= 5000
                && args.getOptionNames().stream().filter(key -> key.startsWith("cvr-"))
                .allMatch(Set.of("cvr-snapshot","cvr-snapshot-sha256","cvr-output","cvr-batch")::contains));
        byte[] bytes;
        try (var in = Files.newInputStream(Path.of(file))) {
            bytes = in.readNBytes(64 * 1024 * 1024 + 1);
        }
        require(bytes.length <= 64 * 1024 * 1024 && digest(bytes).equals(pin));
        Snapshot s = JSON.readValue(bytes, Snapshot.class);
        Window w = s.window;
        require(s.schemaVersion == 1 && FeatureAssembler.FEATURE_ORDER.equals(s.featureOrder)
                && w != null && source.code().equals(w.source) && present(w.sourceId) && present(w.snapshotId)
                && w.start.isBefore(w.split) && w.split.isBefore(w.cutoff) && !w.watermark.isBefore(w.start)
                && w.horizonSeconds > 0 && w.gaps.isEmpty() && s.events.size() <= 100_000);
        // 命令行自行声明 APPROVED 不构成授权。独立受控的摘要包含来源、字段、窗口及审批引用。
        require("SYNTHETIC".equals(s.mode) || ("APPROVED".equals(s.mode) && present(s.approvalRef)
                && pin.equals(System.getenv("RECSYS_CVR_APPROVED_SNAPSHOT_SHA256"))
                && w.sourceId.equals(System.getenv("RECSYS_CVR_SOURCE_ID"))));
        ZoneOffset offset = ZoneOffset.of(w.zone);
        s.events.sort(Comparator.comparing(Row::at).thenComparingLong(Row::id));
        read.executeWithoutResult(status -> compare(source, s, offset, batch));
        publish(s, pin, Path.of(target).toAbsolutePath());
    }

    /** 以无时区列的原始墙钟值绑定固定偏移，规避 JDBC 默认时区和夏令时歧义。 */
    private void compare(AdEventSource source, Snapshot s, ZoneOffset offset, int batch) {
        require(!mapper.hasUndated(source));
        var start = LocalDateTime.ofInstant(s.window.start, offset);
        var end = LocalDateTime.ofInstant(s.window.cutoff, offset);
        Event cursor = null;
        int position = 0;
        while (true) {
            List<Event> page = mapper.page(source, start, end, cursor, batch);
            for (Event e : page) {
                require(position < s.events.size());
                Row r = s.events.get(position++);
                require(r.id == e.id() && r.kind.equals(e.kind()) && e.ts().toInstant(offset).equals(r.at)
                        && Objects.equals(r.userId, e.userId()) && Objects.equals(r.adId, e.adId())
                        && Objects.equals(r.requestId, e.requestId()) && !r.at.isBefore(s.window.start)
                        && r.at.isBefore(s.window.cutoff) && r.visibleAt != null && !r.visibleAt.isBefore(r.at));
                cursor = e;
            }
            if (page.size() < batch) break;
        }
        require(position == s.events.size());
    }

    /** 先建立唯一归因，后判断样本可用性。不可用的最近点击也不能把标签转送给更早的点击。 */
    private static void publish(Snapshot s, String pin, Path target) throws Exception {
        Window w = s.window;
        Map<Key, Row> last = new HashMap<>();
        Set<Key> crossing = new HashSet<>();
        Map<Long, Row> labels = new HashMap<>();
        Set<Long> lateLabels = new HashSet<>();
        Map<String, Integer> counts = new TreeMap<>();
        List<Row> clicks = new ArrayList<>();
        for (String part : List.of("train", "valid")) {
            for (String metric : List.of("Rows", "Positive", "Negative", "Censored", "Clicks", "Covered")) {
                counts.put(part + metric, 0);
            }
        }
        for (Row r : s.events) {
            if (!present(r.requestId) || r.userId == null || r.userId <= 0 || r.adId == null || r.adId <= 0) {
                counts.merge("invalidIdentity", 1, Integer::sum);
                continue;
            }
            Key k = new Key(r.userId, r.requestId, r.adId);
            Row c = last.get(k);
            if (r.kind.equals("CLICK")) {
                if (c != null && c.at.isBefore(w.split) && !r.at.isBefore(w.split)
                        && r.at.isBefore(c.at.plusSeconds(w.horizonSeconds))) crossing.add(k);
                last.put(k, r);
                clicks.add(r);
            } else if (c == null) {
                counts.merge("noPriorClick", 1, Integer::sum);
            } else if (!r.at.isBefore(c.at.plusSeconds(w.horizonSeconds))) {
                counts.merge("outsideWindow", 1, Integer::sum);
            } else if (!r.visibleAt.isBefore(c.at.isBefore(w.split) ? w.split : w.cutoff)) {
                // 迟到记录不能阻挡后续已可见的合法转化，也不能单独制造成熟负例。
                lateLabels.add(c.id);
                counts.merge("lateConversion", 1, Integer::sum);
            } else if (labels.putIfAbsent(c.id, r) != null) {
                counts.merge("extraConversion", 1, Integer::sum);
            }
        }
        List<String> csv = new ArrayList<>(), lineage = new ArrayList<>();
        csv.add("converted,delay_days,elapsed_days,user_id,item_id,category," + String.join(",", s.featureOrder) + ",split");
        for (Row c : clicks) {
            boolean train = c.at.isBefore(w.split);
            String part = train ? "train" : "valid";
            Instant end = train ? w.split : w.cutoff;
            Row v = labels.get(c.id);
            Feature f = c.feature;
            Instant mature = c.at.plusSeconds(w.horizonSeconds);
            counts.merge(part + "Clicks", 1, Integer::sum);
            if (f != null && f.valid(c.at)) counts.merge(part + "Covered", 1, Integer::sum);
            String reason = null;
            if (crossing.contains(new Key(c.userId, c.requestId, c.adId))) reason = "crossing";
            else if (mature.isAfter(w.watermark) || mature.isAfter(end)) reason = part + "Censored";
            else if (!c.visibleAt.isBefore(end) || (v == null && lateLabels.contains(c.id))) reason = "late";
            else if (f == null || !f.valid(c.at)) reason = "unavailableFeature";
            if (reason != null) {
                counts.merge(reason, 1, Integer::sum);
                continue;
            }
            counts.merge(part + "Rows", 1, Integer::sum);
            counts.merge(part + (v == null ? "Negative" : "Positive"), 1, Integer::sum);
            String delay = v == null ? "-1" : Double.toString(Duration.between(c.at, v.at).toNanos() / 86400e9);
            csv.add((v == null ? "0," : "1,") + delay + "," + (w.horizonSeconds / 86400.0)
                    + "," + c.userId + "," + f.itemId + ",\"" + f.category.replace("\"", "\"\"") + "\","
                    + String.join(",", f.dense.stream().map(Object::toString).toList()) + "," + part);
            lineage.add(JSON.writeValueAsString(List.of(c.id, v == null ? "" : v.id, f.version, part)));
        }
        require(!Files.exists(target, LinkOption.NOFOLLOW_LINKS));
        Files.createDirectories(target.getParent());
        Path stage = Files.createTempDirectory(target.getParent(), ".cvr-");
        try {
            Path rows = Files.write(stage.resolve("samples.csv"), csv);
            Path links = Files.write(stage.resolve("lineage.jsonl"), lineage);
            require(Files.readAllLines(rows).equals(csv) && Files.readAllLines(links).equals(lineage)
                    && lineage.size() + 1 == csv.size());
            JSON.writeValue(stage.resolve("manifest.json").toFile(), Map.of(
                    "schemaVersion", 1, "mode", s.mode, "approvalRef", Objects.toString(s.approvalRef, ""),
                    "window", w, "featureOrder", s.featureOrder, "quality", counts, "sourceRows", s.events.size(),
                    "snapshotSha256", pin, "samplesSha256", digest(Files.readAllBytes(rows)),
                    "lineageSha256", digest(Files.readAllBytes(links))));
            Files.move(stage, target, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            if (Files.exists(stage)) {
                for (String name : List.of("manifest.json", "samples.csv", "lineage.jsonl"))
                    Files.deleteIfExists(stage.resolve(name));
                Files.delete(stage);
            }
        }
    }

    /** 仅对外展示汇总，关联记录不进入日志。 */
    static String quality(Path directory) throws Exception {
        var manifest = JSON.readTree(directory.resolve("manifest.json").toFile());
        require(digest(Files.readAllBytes(directory.resolve("samples.csv"))).equals(manifest.path("samplesSha256").asText())
                && digest(Files.readAllBytes(directory.resolve("lineage.jsonl"))).equals(manifest.path("lineageSha256").asText()));
        var quality = manifest.path("quality");
        require(quality.isObject() && quality.size() <= 32);
        var fields = quality.fields();
        while (fields.hasNext()) {
            var field = fields.next();
            require(field.getKey().matches("[a-zA-Z]{1,32}") && field.getValue().isInt() && field.getValue().intValue() >= 0);
        }
        return quality.toString();
    }

    static String digest(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static boolean present(String value) { return value != null && !value.isBlank(); }
    static void require(boolean ok) {
        if (!ok) throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
    }
}
