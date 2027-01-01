package com.recsys.recengine;

import static com.recsys.platform.web.BusinessBody.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.recsys.common.error.ErrorCode;
import com.recsys.content.persistence.mapper.BusinessMapper;
import com.recsys.platform.security.ResourceAccess;
import com.recsys.platform.web.PublicHttpException;

import jakarta.servlet.http.*;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/** 单组织隔离策略库。命令回执与配置使用同一不可变记录，绝不下发到在线分桶。 */
@RestController
@RequestMapping(value = OperationsController.BASE, produces = "application/json")
@ConditionalOnProperty(
        name = {"recsys.operations.enabled", "recsys.security.enabled"},
        havingValue = "true")
@PreAuthorize("hasRole('ADMIN')")
public class OperationsController {
    static final String BASE = "/api/console/operations";
    private final BusinessMapper db;
    private final ResourceAccess access;
    private final boolean writes;

    public OperationsController(
            BusinessMapper db,
            ResourceAccess access,
            @Value("${recsys.operations.writes:false}") boolean writes) {
        this.db = db;
        this.access = access;
        this.writes = writes;
    }

    @ModelAttribute
    void protect(HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        access.actor();
        if (!db.bound(access.scope())) throw new PublicHttpException(ErrorCode.FORBIDDEN);
    }

    private void authorize(String domain, String scene) {
        input(
                Set.of("strategies", "search-rules").contains(domain)
                        && scene.matches("[a-z][a-z0-9_-]{0,31}"));
        access.require("console_operation", domain + "/" + scene, "view");
    }

    private OperationSample sample(String scene, String batch) {
        input(batch.matches("ops-[a-z0-9-]{1,48}"));
        var rows = parse(db.batch(access.scope(), "PREVIEW", batch));
        input(rows.size() == 1 && scene.equals(rows.get(0).path("scene").asText()));
        var sample = new OperationSample(batch, rows.get(0));
        var ids = sample.ids();
        if (!ids.isEmpty()) check(db.allowed(ids).size() == ids.size());
        return sample;
    }

    private List<JsonNode> history(String domain, String scene, String version) {
        return db.configurations(access.scope(), domain, scene, version).stream()
                .map(com.recsys.platform.web.BusinessBody::parse)
                .toList();
    }

    private JsonNode baseline(String domain, String scene, String version) {
        if (!"0".equals(version))
            return history(domain, scene, version).stream()
                    .findFirst()
                    .orElseThrow(() -> new PublicHttpException(ErrorCode.NOT_FOUND))
                    .get("config");
        return parse(
                domain.equals("strategies")
                        ? "{\"hot\":\"100\",\"rank\":\"weighted\",\"rerank\":\"none\"}"
                        : "{}");
    }

    /** 公开批次索引只含场景、截止时间和批次号。 */
    @GetMapping("/samples")
    public List<Map<String, String>> samples(@RequestParam String domain) {
        input(Set.of("strategies", "search-rules").contains(domain));
        var result = new ArrayList<Map<String, String>>();
        for (String row : db.rows(access.scope(), "PREVIEW")) {
            var r = parse(row);
            String id = r.get("id").asText();
            if (!id.startsWith("ops-")) continue;
            String scene = r.at("/facts/0/scene").asText();
            if (access.allows("console_operation", domain + "/" + scene, "view"))
                result.add(Map.of("batch", id, "scene", scene, "time", r.get("time").asText()));
            if (result.size() == 100) break;
        }
        return result;
    }

    /** 报表分桶证据必须命中相同文件引用，未覆盖时返回空集合。 */
    @GetMapping("/experiment-series")
    public List<JsonNode> series(@RequestParam String file) {
        access.require("experiment", "current", "view");
        input(
                file.length() <= 256
                        && file.matches("ab-report-[A-Za-z0-9._-]+[.]csv")
                        && !file.contains(".."));
        access.require("report", file, "view");
        var result = new ArrayList<JsonNode>();
        for (var row : db.rows(access.scope(), "PREVIEW")) {
            var r = parse(row);
            if (!r.get("id").asText().startsWith("series-")) continue;
            for (var point : r.get("facts"))
                if (file.equals(point.path("file").asText())) {
                    var copy = (com.fasterxml.jackson.databind.node.ObjectNode) point.deepCopy();
                    result.add(
                            copy.retain(
                                    "date",
                                    "version",
                                    "bucket",
                                    "assigned",
                                    "served",
                                    "visible",
                                    "mature",
                                    "clicked",
                                    "guard",
                                    "strategy"));
                    input(result.size() <= 100);
                }
        }
        result.sort(Comparator.comparing(p -> p.path("date").asText()));
        return result;
    }

    @GetMapping("/{domain}")
    @Transactional(readOnly = true)
    public Map<String, Object> state(
            @PathVariable String domain, @RequestParam String scene, @RequestParam String batch) {
        authorize(domain, scene);
        var s = sample(scene, batch);
        var versions = history(domain, scene, null);
        var config =
                versions.isEmpty()
                        ? baseline(domain, scene, "0")
                        : versions.getFirst().get("config");
        // 不把在本批已被抑制的历史词项带回浏览器。
        if (domain.equals("search-rules"))
            for (var v : versions) {
                var rule = v.get("config");
                if (!rule.isEmpty()) s.validate(true, rule);
            }
        var out = new LinkedHashMap<String, Object>();
        out.put("scene", scene);
        out.put("batch", batch);
        out.put("versions", versions);
        out.put("config", config);
        out.put("size", s.ids().size());
        // 独立回读当前指针并重放，无线上实验和模型流量。
        var effective = versions.isEmpty() ? "0" : versions.getFirst().get("version").asText();
        out.put("adoptedVersion", effective);
        out.put(
                "execution",
                s.execute(domain.equals("search-rules"), config, config.path("word").asText()));
        if (domain.equals("search-rules")) {
            out.put("terms", s.terms);
            out.put("dictionary", s.source.get("dictionary"));
        }
        out.put(
                "writable",
                writes && access.allows("console_operation", domain + "/" + scene, "publish"));
        out.put(
                "recent",
                db.recent(access.scope(), access.actor(), domain, scene, false).stream()
                        .map(com.recsys.platform.web.BusinessBody::parse)
                        .toList());
        return out;
    }

    private static String digest(byte[] bytes) {
        try {
            return HexFormat.of()
                    .formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private JsonNode body(HttpServletRequest request, String path) {
        return read(
                request,
                path,
                "scene",
                "batch",
                "expectedVersion",
                "config",
                "target",
                "reason",
                "proof");
    }

    /** 发布时在锁内重算，候选、版本、配置及操作意图必须与预览一致。 */
    private Map<String, Object> evaluate(String domain, JsonNode input) {
        String scene = input.path("scene").asText(), batch = input.path("batch").asText();
        authorize(domain, scene);
        var s = sample(scene, batch);
        var versions = history(domain, scene, null);
        String head = versions.isEmpty() ? "0" : versions.getFirst().get("version").asText();
        check(head.equals(input.path("expectedVersion").textValue()));
        boolean search = domain.equals("search-rules");
        var config = input.path("config");
        if (input.has("target")) {
            number(input.get("target"));
            check(
                    !head.equals(input.get("target").asText())
                            && baseline(domain, scene, input.get("target").asText())
                                    .equals(config));
        }
        input(config.isObject());
        if (!search || !config.isEmpty() || !input.has("target")) s.validate(search, config);
        var old =
                versions.isEmpty()
                        ? baseline(domain, scene, "0")
                        : versions.getFirst().get("config");
        var word = config.path("word").asText(old.path("word").asText());
        if (search && !old.isEmpty()) s.validate(true, old);
        if (search) check(s.terms.stream().anyMatch(t -> word.equals(t.path("word").asText())));
        var before = s.execute(search, old, word);
        var after = s.execute(search, config, word);
        var intent = (com.fasterxml.jackson.databind.node.ObjectNode) input.deepCopy();
        intent.remove("proof");
        var binding =
                JsonNodeFactory.instance
                        .arrayNode()
                        .add(domain)
                        .add(access.scope())
                        .add(access.actor())
                        .add(intent)
                        .add(s.source);
        var proof = digest(binding.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return Map.of(
                "batch", batch, "version", head, "before", before, "after", after, "proof", proof);
    }

    @PostMapping("/{domain}/preview")
    @Transactional(readOnly = true)
    public Map<String, Object> preview(@PathVariable String domain, HttpServletRequest request) {
        return evaluate(domain, body(request, BASE + "/" + domain + "/preview"));
    }

    @GetMapping("/{domain}/commands/{id}")
    public JsonNode receipt(
            @PathVariable String domain, @PathVariable UUID id, @RequestParam String scene) {
        authorize(domain, scene);
        var result = parse(db.receipt(access.scope(), access.actor(), id.toString())).get("result");
        if (!domain.equals(result.get("domain").asText())
                || !scene.equals(result.get("resourceId").asText()))
            throw new PublicHttpException(ErrorCode.NOT_FOUND);
        return result;
    }

    @PutMapping("/{domain}/commands/{id}")
    @Transactional
    public JsonNode commit(
            @PathVariable String domain, @PathVariable UUID id, HttpServletRequest request) {
        if (!writes) throw new PublicHttpException(ErrorCode.FORBIDDEN);
        var b = body(request, BASE + "/" + domain + "/commands/" + id);
        String scope = access.scope(), actor = access.actor(), scene = b.path("scene").asText();
        authorize(domain, scene);
        access.require("console_operation", domain + "/" + scene, "publish");
        input(
                b.path("reason").isTextual()
                        && !b.get("reason").asText().isBlank()
                        && b.get("reason").asText().length() <= 120);
        check(scope.equals(db.lockOperations(scope)));
        var previous = db.receipt(scope, actor, id.toString());
        if (previous != null) {
            check(parse(previous).get("intent").equals(b));
            return receipt(domain, id, scene);
        }
        check(evaluate(domain, b).get("proof").equals(b.path("proof").textValue()));
        long version = number(b.get("expectedVersion"));
        check(!baseline(domain, scene, Long.toString(version)).equals(b.get("config")));
        var result =
                JsonNodeFactory.instance
                        .objectNode()
                        .put("domain", domain)
                        .put("resourceId", scene)
                        .put("action", b.has("target") ? "ROLLBACK" : "PUBLISH")
                        .put("commandId", id.toString())
                        .put("before", "" + version)
                        .put("version", "" + (version + 1))
                        .put("state", "SUCCEEDED")
                        .put("updatedAt", java.time.Instant.now().toString());
        check(db.record(scope, actor, id.toString(), b.toString(), result.toString()) == 1);
        return result;
    }
}
