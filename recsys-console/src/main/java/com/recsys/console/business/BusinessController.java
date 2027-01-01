package com.recsys.console.business;

import static com.recsys.platform.web.BusinessBody.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import com.recsys.common.error.ErrorCode;
import com.recsys.console.jobs.JobRecovery;
import com.recsys.content.persistence.mapper.BusinessMapper;
import com.recsys.platform.security.ResourceAccess;
import com.recsys.platform.web.PublicHttpException;

import jakarta.servlet.http.*;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.*;
import java.util.*;

/** 受限管理端入口，原号只允许本人在当前部署核对。 */
@RestController
@RequestMapping(value = "/api/console", produces = "application/json")
@PreAuthorize("hasRole('ADMIN')")
@ConditionalOnProperty(name = "recsys.business.enabled", havingValue = "true")
public class BusinessController {
    private final BusinessQuery query;
    private final BusinessMapper db;
    private final ResourceAccess access;
    private final boolean writes;
    private final CatalogImportJob job;

    public BusinessController(
            BusinessQuery query,
            BusinessMapper db,
            ResourceAccess access,
            @Value("${recsys.business.catalog-writes:false}") boolean writes) {
        this.query = query;
        this.db = db;
        this.access = access;
        this.writes = writes;
        this.job = new CatalogImportJob(db);
    }

    @ModelAttribute
    void protect(HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        access.actor();
        if (!db.bound(access.scope())) throw new PublicHttpException(ErrorCode.FORBIDDEN);
    }

    /** 按当前会话返回各域可见范围。开关停写时仍允许查询回执。 */
    @GetMapping("/access")
    public Map<String, Object> permissions() {
        List<String> areas =
                List.of("items", "events", "users", "audit").stream()
                        .filter(k -> access.allows("console_business", k, "view"))
                        .toList();
        var jobs =
                List.of("view", "validate", "run", "resume", "cancel").stream()
                        .filter(k -> access.allows("pipeline", CatalogImportJob.PIPELINE, k))
                        .toList();
        return Map.of(
                "areas",
                areas,
                "scope",
                access.scope(),
                "version",
                "1",
                "jobs",
                jobs,
                "manage",
                writes
                        && areas.contains("items")
                        && access.allows("console_business", "items", "manage"));
    }

    /** 敏感筛选只从受限正文读取，公开单页最多一百行。 */
    @PostMapping("/{kind:events|users|audit}/search")
    public BusinessQuery.Page search(@PathVariable String kind, HttpServletRequest request) {
        var b = read(request, "/api/console/" + kind + "/search", "filter", "cursor", "limit");
        input(
                b.path("filter").isObject()
                        && (!b.has("cursor") || b.path("cursor").isTextual())
                        && (!b.has("limit") || b.path("limit").isInt()));
        Map<String, String> f = new HashMap<>();
        b.get("filter")
                .fields()
                .forEachRemaining(
                        e -> {
                            input(e.getValue().isTextual());
                            f.put(e.getKey(), e.getValue().asText());
                        });
        int limit = b.path("limit").asInt(20);
        input(limit > 0 && limit <= 100);
        try {
            return query.page(kind, f, b.path("cursor").textValue(), limit);
        } catch (DateTimeException e) {
            throw new PublicHttpException(ErrorCode.BAD_REQUEST);
        }
    }

    /** 保留旧元数据查询，新列表按授权筛选并使用快照游标。 */
    @GetMapping("/catalog/items")
    public BusinessQuery.Page items(@RequestParam Map<String, String> args) {
        var f = new HashMap<>(args);
        String cursor = f.remove("cursor");
        return query.page("items", f, cursor, 20);
    }

    /** 同分类关联只展示仍在架的候选。 */
    @GetMapping("/catalog/items/{id}")
    public Map<String, Object> item(@PathVariable String id) {
        var rows = query.page("items", Map.of("id", id), null, 1).items();
        if (rows.isEmpty()) throw new PublicHttpException(ErrorCode.NOT_FOUND);
        var row = rows.getFirst();
        var related =
                query
                        .page("items", Map.of("category", row.path("category").asText()), null, 6)
                        .items()
                        .stream()
                        .filter(
                                r ->
                                        !id.equals(r.path("id").asText())
                                                && "上架".equals(r.path("status").asText()))
                        .limit(5)
                        .toList();
        return Map.of("item", row, "related", related);
    }

    /** 同兴趣用户按逐对象授权后的集合计算，缺少历史不补推。 */
    @GetMapping("/users/{id}/history")
    public Map<String, Object> history(@PathVariable String id) {
        access.require("console_user", id, "view");
        var users = query.page("users", Map.of(), null, 5000).items();
        var current =
                users.stream()
                        .filter(r -> id.equals(r.path("id").asText()))
                        .findFirst()
                        .orElseThrow(() -> new PublicHttpException(ErrorCode.NOT_FOUND));
        var related =
                users.stream()
                        .filter(
                                r ->
                                        !id.equals(r.path("id").asText())
                                                && !current.path("categories").isEmpty()
                                                && r.path("categories")
                                                        .equals(current.path("categories")))
                        .limit(5)
                        .toList();
        var changes =
                db.recent(access.scope(), access.actor(), "user", id, false).stream()
                        .map(com.recsys.platform.web.BusinessBody::parse)
                        .toList();
        return Map.of("item", current, "related", related, "changes", changes);
    }

    /** 汇总与明细共用同一批次和 UTC 日界。 */
    @GetMapping("/analytics/overview")
    public Map<String, Object> overview(
            @RequestParam LocalDate date,
            @RequestParam(defaultValue = "") String scene,
            @RequestParam(defaultValue = "") String batch) {
        return query.overview(date, scene, batch);
    }

    /** 预检不创建作业，批准引用不能指向任意文件。 */
    @PostMapping("/catalog/import-checks")
    public CatalogImportJob.Plan inspect(HttpServletRequest request) {
        access.require("console_business", "items", "view");
        JobRecovery.authorize(access, CatalogImportJob.PIPELINE, "VALIDATE");
        return job.inspect(
                access.scope(),
                access.actor(),
                read(request, "/api/console/catalog/import-checks", "ref").path("ref").asText(""));
    }

    /** 刷新后按当前身份恢复最近二十条，关闭写入不撤下回执。 */
    @GetMapping("/catalog/commands")
    public List<JsonNode> recent() {
        access.require("console_business", "items", "view");
        boolean imports = access.allows("pipeline", CatalogImportJob.PIPELINE, "view");
        return db.recent(access.scope(), access.actor(), "catalog", null, imports).stream()
                .map(com.recsys.platform.web.BusinessBody::parse)
                .toList();
    }

    /** 按原始命令号与主体查询。导入记录另验管线权限。 */
    @GetMapping("/catalog/commands/{id}")
    public JsonNode receipt(@PathVariable UUID id) {
        access.require("console_business", "items", "view");
        var result = parse(db.receipt(access.scope(), access.actor(), id.toString())).get("result");
        if (!"catalog".equals(result.path("domain").asText()))
            throw new PublicHttpException(ErrorCode.NOT_FOUND);
        if (result.has("pipeline")) access.require("pipeline", CatalogImportJob.PIPELINE, "view");
        return result;
    }

    /** 内容条件更新和原号记录在同一主库提交。停止新写不影响上面的回查。 */
    @Transactional
    @PutMapping("/catalog/commands/{id}")
    public JsonNode command(@PathVariable UUID id, HttpServletRequest request) {
        access.require("console_business", "items", "view");
        access.require("console_business", "items", "manage");
        if (!writes) throw new PublicHttpException(ErrorCode.FORBIDDEN);
        var body =
                read(
                        request,
                        "/api/console/catalog/commands/" + id,
                        "resourceId",
                        "action",
                        "expectedVersion",
                        "digest",
                        "reason");
        String scope = access.scope(),
                actor = access.actor(),
                ref = body.path("resourceId").asText("");
        String action = body.path("action").asText("");
        boolean publish = Set.of("PUBLISH", "WITHDRAW").contains(action);
        if (!publish) {
            input(Set.of("RUN", "RESUME", "CANCEL").contains(action));
            access.require("pipeline", CatalogImportJob.PIPELINE, "view");
            JobRecovery.authorize(access, CatalogImportJob.PIPELINE, action);
        }
        String old = db.receipt(scope, actor, id.toString());
        if (old != null) {
            check(parse(old).get("intent").equals(body));
            return receipt(id);
        }
        long version = number(body.path("expectedVersion"));
        var result =
                JsonNodeFactory.instance
                        .objectNode()
                        .put("domain", "catalog")
                        .put("commandId", id.toString())
                        .put("resourceId", ref)
                        .put("action", action)
                        .put("before", String.valueOf(version))
                        .put("updatedAt", Instant.now().toString())
                        .put("state", "SUCCEEDED")
                        .put("version", String.valueOf(version + 1));
        if (publish)
            check(
                    db.publish(number(body.path("resourceId")), version, action.equals("PUBLISH"))
                            == 1);
        else {
            JobRecovery.validate(action, version > 0, version);
            job.step(scope, actor, ref, action, body, result);
        }
        check(db.record(scope, actor, id.toString(), body.toString(), result.toString()) == 1);
        return result;
    }
}
