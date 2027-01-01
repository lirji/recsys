package com.recsys.console.business;

import static com.recsys.platform.web.BusinessBody.*;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.recsys.common.error.ErrorCode;
import com.recsys.content.persistence.mapper.BusinessMapper;
import com.recsys.platform.security.ResourceAccess;
import com.recsys.platform.web.PublicHttpException;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.time.*;
import java.util.*;
import java.util.stream.Stream;

/** 限定隔离数据规模。授权后才生成统计和游标，数据或授权变化时要求从头读取。 */
@Service
@ConditionalOnProperty(name = "recsys.business.enabled", havingValue = "true")
public class BusinessQuery {
    private static final Map<String, Set<String>> KEYS =
            Map.of(
                    "events",
                            Set.of(
                                    "date", "scene", "type", "userId", "itemId", "request", "batch",
                                    "status", "from", "to"),
                    "items", Set.of("id", "title", "category", "tags", "status", "vector"),
                    "users", Set.of("id", "categories", "activity", "cold"),
                    "audit", Set.of("id", "actor", "resourceId", "action", "date", "from", "to"));
    private final BusinessMapper db;
    private final ResourceAccess access;
    private final Map<String, String> cursors =
            Collections.synchronizedMap(
                    new LinkedHashMap<>() {
                        protected boolean removeEldestEntry(Map.Entry<String, String> e) {
                            return size() > 1024;
                        }
                    });

    public BusinessQuery(BusinessMapper db, ResourceAccess access) {
        this.db = db;
        this.access = access;
    }

    record Page(
            List<JsonNode> items,
            String nextCursor,
            String asOf,
            String coverage,
            String source,
            String batch,
            String startAt) {}

    private List<JsonNode> rows(String kind) {
        var rows = db.rows(access.scope(), kind);
        if (rows.size() > 5000) throw new PublicHttpException(ErrorCode.SERVICE_UNAVAILABLE);
        return rows.stream().map(com.recsys.platform.web.BusinessBody::parse).toList();
    }

    static String digest(String input) {
        try {
            return HexFormat.of()
                    .formatHex(
                            java.security.MessageDigest.getInstance("SHA-256")
                                    .digest(
                                            input.getBytes(
                                                    java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean matches(JsonNode row, Map<String, String> filter) {
        for (var entry : filter.entrySet()) {
            String key = entry.getKey(), v = entry.getValue();
            String value = row.path(key).asText("");
            boolean match =
                    switch (key) {
                        case "date" ->
                                Instant.parse(row.path("time").asText())
                                        .atZone(ZoneOffset.UTC)
                                        .toLocalDate()
                                        .toString()
                                        .equals(v);
                        case "from" ->
                                !Instant.parse(row.path("time").asText())
                                        .isBefore(Instant.parse(v));
                        case "to" ->
                                Instant.parse(row.path("time").asText()).isBefore(Instant.parse(v));
                        case "batch" -> true;
                        case "title", "tags" ->
                                value.toLowerCase(Locale.ROOT).contains(v.toLowerCase(Locale.ROOT));
                        case "categories" ->
                                row.path(key)
                                        .toString()
                                        .contains(
                                                new com.fasterxml.jackson.databind.node.TextNode(v)
                                                        .toString());
                        default -> value.equals(v);
                    };
            if (!match) return false;
        }
        return true;
    }

    private static ObjectNode fields(JsonNode row, String... keys) {
        ObjectNode safe = new ObjectMapper().createObjectNode();
        for (String k : keys)
            if (row.hasNonNull(k) && row.get(k).isTextual()) safe.put(k, row.get(k).asText());
        return safe;
    }

    /** 物料在数据库内分页。游标绑定授权主体、筛选条件和完整结果摘要，变更后要求重新查询。 */
    private Page itemPage(Map<String, String> filter, String cursor, int limit) {
        String prefix = digest(new ObjectMapper().valueToTree(List.of(
                access.scope(), access.actor(), "items", new TreeMap<>(filter), limit)).toString()) + ":";
        String saved = cursor == null ? null : cursors.get(cursor);
        check(cursor == null || (saved != null && saved.startsWith(prefix)));
        int offset = saved == null ? 0 : Integer.parseInt(saved.substring(saved.lastIndexOf(':') + 1));
        var result = parse(db.itemPage(filter, offset, limit + 1));
        String binding = prefix + result.get("snapshot").asText() + ":";
        check(saved == null || saved.startsWith(binding));
        var items = new ArrayList<JsonNode>();
        result.get("items").forEach(items::add);
        String next = null;
        if (items.size() > limit) {
            items.removeLast();
            next = UUID.randomUUID().toString();
            cursors.put(next, binding + (offset + limit));
        }
        return new Page(items, next, "", "单组织权威库", "items", "", "");
    }

    /** 每个冻结事件批次都是完整快照。客户传入的批次只能在获权范围中选择。 */
    Page page(String kind, Map<String, String> filter, String cursor, int limit) {
        input(
                KEYS.containsKey(kind)
                        && KEYS.get(kind).containsAll(filter.keySet())
                        && limit > 0
                        && limit <= 5000);
        access.require("console_business", kind, "view");
        if (!db.bound(access.scope())) throw new PublicHttpException(ErrorCode.FORBIDDEN);
        if (kind.equals("items")) return itemPage(filter, cursor, limit);
        String scope = access.scope(), actor = access.actor(), batch = "", asOf = "", startAt = "";
        String coverage = "单组织权威库";
        List<JsonNode> data = new ArrayList<>();
        if (kind.equals("events")) {
            var snapshot =
                    rows("EVENTS").stream()
                            .filter(
                                    r ->
                                            !filter.containsKey("batch")
                                                    || r.path("id")
                                                            .asText()
                                                            .equals(filter.get("batch")))
                            .findFirst()
                            .orElseThrow(() -> new PublicHttpException(ErrorCode.NOT_FOUND));
            startAt = Instant.parse(snapshot.path("start").asText()).toString();
            batch = snapshot.get("id").asText();
            asOf = Instant.parse(snapshot.get("time").asText()).toString();
            coverage = "冻结快照 · UTC · v1 · 限授权用户";
            for (var r : snapshot.get("facts")) {
                var fact =
                        fields(
                                r,
                                "id",
                                "userId",
                                "itemId",
                                "request",
                                "time",
                                "scene",
                                "type",
                                "status",
                                "exposure",
                                "click",
                                "recall");
                if (!fact.path("userId").asText("").matches("[1-9][0-9]{0,18}")
                        || !fact.hasNonNull("id")
                        || !fact.hasNonNull("time")
                        || !fact.hasNonNull("scene")
                        || !fact.hasNonNull("request"))
                    throw new PublicHttpException(ErrorCode.SERVICE_UNAVAILABLE);
                var time = Instant.parse(fact.get("time").asText());
                if (time.isBefore(Instant.parse(startAt)) || !time.isBefore(Instant.parse(asOf)))
                    throw new PublicHttpException(ErrorCode.SERVICE_UNAVAILABLE);
                data.add(fact);
            }
        } else {
            data.addAll(rows(kind));
            if (kind.equals("audit")) {
                coverage = "本域命令及已接入投影，其他域未覆盖 · 差异仅显示版本";
                for (var b : rows("AUDIT"))
                    for (var r : b.get("facts"))
                        data.add(
                                fields(
                                        r,
                                        "id",
                                        "actor",
                                        "action",
                                        "resourceId",
                                        "before",
                                        "version",
                                        "state",
                                        "time",
                                        "domain"));
            }
        }

        if (data.size() > 5000) throw new PublicHttpException(ErrorCode.SERVICE_UNAVAILABLE);
        Map<String, Boolean> users = new HashMap<>();
        Map<String, JsonNode> unique = new LinkedHashMap<>();
        for (var r : data) {
            String uid =
                    switch (kind) {
                        case "events" -> r.path("userId").asText();
                        case "users" -> r.path("id").asText();
                        case "audit" ->
                                "INTERESTS".equals(r.path("action").asText())
                                        ? r.path("resourceId").asText()
                                        : null;
                        default -> null;
                    };
            if (uid != null
                    && !users.computeIfAbsent(uid, u -> access.allows("console_user", u, "view")))
                continue;
            if (!matches(r, filter)) continue;
            if (kind.equals("audit")) {
                var a = (ObjectNode) r;
                a.put(
                        "actor",
                        "主体 " + digest(scope + "|" + r.path("actor").asText()).substring(0, 10));
                a.remove("owner_id");
            }
            unique.putIfAbsent(r.path("domain").asText("") + "/" + r.path("id").asText(), r);
        }
        var visible = new ArrayList<>(unique.values());
        if (kind.equals("audit") || kind.equals("events"))
            visible.sort(
                    Comparator.comparing((JsonNode r) -> Instant.parse(r.path("time").asText()))
                            .reversed()
                            .thenComparing(r -> r.path("id").asText()));
        if (kind.equals("audit") && !visible.isEmpty()) {
            asOf = Instant.parse(visible.getFirst().path("time").asText()).toString();
            coverage += " · 最近授权记录时间，非完整水位";
        }
        String binding =
                digest(
                        new ObjectMapper()
                                .valueToTree(
                                        List.of(
                                                scope,
                                                actor,
                                                kind,
                                                new TreeMap<>(filter),
                                                batch,
                                                asOf,
                                                limit,
                                                visible))
                                .toString());
        int start = 0;
        if (cursor != null) {
            var value = cursors.get(cursor);
            check(value != null && value.startsWith(binding + ":"));
            start = Integer.parseInt(value.substring(binding.length() + 1));
        }
        int end = Math.min(start + limit, visible.size());
        String next = null;
        if (end < visible.size()) {
            next = UUID.randomUUID().toString();
            cursors.put(next, binding + ":" + end);
        }
        return new Page(visible.subList(start, end), next, asOf, coverage, kind, batch, startAt);
    }

    /** 同一授权快照按事件时间取日，重复、迟到和未归因行只在明细显示。 */
    Map<String, Object> overview(LocalDate date, String scene, String batch) {
        var filter = new HashMap<String, String>();
        if (!scene.isBlank()) filter.put("scene", scene);
        if (!batch.isBlank()) filter.put("batch", batch);
        var page = page("events", filter, null, 5000);
        var days =
                Stream.concat(
                                java.util.stream.IntStream.range(0, 7).mapToObj(date::minusDays),
                                Stream.of(date.minusYears(1)))
                        .map(day -> metrics(day, page))
                        .toList();
        return Map.of(
                "items",
                days,
                "asOf",
                page.asOf(),
                "coverage",
                page.coverage(),
                "batch",
                page.batch(),
                "source",
                "events");
    }

    static Map<String, String> metrics(LocalDate day, Page page) {
        Map<String, String> out = new LinkedHashMap<>();
        out.put("id", day.toString());
        if (day.atStartOfDay(ZoneOffset.UTC).toInstant().isBefore(Instant.parse(page.startAt()))
                || !day.atStartOfDay(ZoneOffset.UTC)
                        .toInstant()
                        .isBefore(Instant.parse(page.asOf()))) {
            for (String metric : List.of("recommend", "search", "visible", "ctr", "cvr"))
                out.put(metric, "未知");
            out.put("reason", "超出快照覆盖范围");
            return out;
        }
        Set<String> visible = new HashSet<>(),
                clicked = new HashSet<>(),
                clicks = new HashSet<>(),
                converted = new HashSet<>();
        Set<String> search = new HashSet<>(), recommend = new HashSet<>();
        for (var r : page.items()) {
            if (!matches(r, Map.of("date", day.toString()))
                    || !"有效".equals(r.path("status").asText())) continue;
            String key = List.of(r.path("scene").asText(), r.path("request").asText()).toString();
            String identity =
                    r.path("scene").asText()
                            + "/"
                            + r.path("userId").asText()
                            + "/"
                            + r.path("itemId").asText()
                            + "/";
            String exposure = identity + r.path("exposure").asText(),
                    click = identity + r.path("click").asText();
            switch (r.path("type").asText()) {
                case "推荐" -> recommend.add(key);
                case "搜索" -> search.add(key);
                case "曝光" -> {
                    if (r.hasNonNull("exposure")) visible.add(exposure);
                }
                case "点击" -> {
                    if (r.hasNonNull("exposure")) clicked.add(exposure);
                    if (r.hasNonNull("click")) clicks.add(click);
                }
                case "转化" -> {
                    if (r.hasNonNull("click")) converted.add(click);
                }
            }
        }
        clicked.retainAll(visible);
        converted.retainAll(clicks);
        out.put("recommend", String.valueOf(recommend.size()));
        out.put("search", String.valueOf(search.size()));
        out.put("visible", String.valueOf(visible.size()));
        boolean mature =
                !day.plusDays(1)
                        .atStartOfDay(ZoneOffset.UTC)
                        .toInstant()
                        .isAfter(Instant.parse(page.asOf()));
        out.put("ctr", ratio(clicked.size(), visible.size(), mature));
        out.put("cvr", ratio(converted.size(), clicks.size(), mature));
        return out;
    }

    private static String ratio(int n, int d, boolean mature) {
        return !mature
                ? "未成熟"
                : d == 0
                        ? "无样本"
                        : String.format(Locale.ROOT, "%.2f%% (%d/%d)", 100.0 * n / d, n, d);
    }
}
