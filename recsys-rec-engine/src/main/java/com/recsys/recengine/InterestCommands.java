package com.recsys.recengine;

import static com.recsys.platform.web.BusinessBody.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.recsys.common.error.ErrorCode;
import com.recsys.content.persistence.mapper.BusinessMapper;
import com.recsys.platform.security.ResourceAccess;
import com.recsys.platform.web.PublicHttpException;
import com.recsys.user.persistence.mapper.UserProfileMapper;

import jakarta.servlet.http.*;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/** 单组织同库模式，版本更新与审计同一事务。停写时仍按原号读取。 */
@RestController
@RequestMapping(value = "/api/user/{uid}/interest-commands", produces = "application/json")
@PreAuthorize("hasRole('ADMIN')")
@ConditionalOnProperty(name = "recsys.business.versioned-interests", havingValue = "true")
public class InterestCommands {
    private final UserProfileMapper profiles;
    private final BusinessMapper records;
    private final ResourceAccess access;
    private final boolean writes;

    public InterestCommands(
            UserProfileMapper profiles,
            BusinessMapper records,
            ResourceAccess access,
            @Value("${recsys.business.interest-writes:false}") boolean writes) {
        this.profiles = profiles;
        this.records = records;
        this.access = access;
        this.writes = writes;
    }

    @ModelAttribute
    void protect(HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        access.actor();
        if (!records.bound(access.scope())) throw new PublicHttpException(ErrorCode.FORBIDDEN);
    }

    @GetMapping
    public JsonNode current(@PathVariable long uid) {
        access.require("console_user", "" + uid, "view");
        return parse(profiles.snapshot(uid));
    }

    /** 仅展示本人的原号和版本，不向历史列表泄露兴趣原文。 */
    @GetMapping("/recent")
    public List<JsonNode> recent(@PathVariable long uid) {
        access.require("console_user", "" + uid, "view");
        return records.recent(access.scope(), access.actor(), "user", "" + uid, false).stream()
                .map(com.recsys.platform.web.BusinessBody::parse)
                .toList();
    }

    @GetMapping("/{id}")
    public JsonNode receipt(@PathVariable long uid, @PathVariable UUID id) {
        access.require("console_user", "" + uid, "view");
        var result =
                parse(records.receipt(access.scope(), access.actor(), id.toString())).get("result");
        if (!"INTERESTS".equals(result.path("action").asText())
                || !Long.toString(uid).equals(result.path("resourceId").asText()))
            throw new PublicHttpException(ErrorCode.NOT_FOUND);
        return result;
    }

    static void categories(JsonNode list) {
        input(list.isArray() && list.size() <= 32);
        Set<String> seen = new HashSet<>();
        for (var category : list)
            input(
                    category.isTextual()
                            && !category.asText().isBlank()
                            && category.asText().length() <= 48
                            && seen.add(category.asText()));
    }

    @Transactional
    @PutMapping("/{id}")
    public JsonNode save(
            @PathVariable long uid, @PathVariable UUID id, HttpServletRequest request) {
        if (!writes) throw new PublicHttpException(ErrorCode.FORBIDDEN);
        access.require("console_user", "" + uid, "view");
        access.require("console_user", "" + uid, "edit_interests");
        var b =
                read(
                        request,
                        "/api/user/" + uid + "/interest-commands/" + id,
                        "resourceId",
                        "action",
                        "expectedVersion",
                        "categories");
        input(number(b.path("resourceId")) == uid && "INTERESTS".equals(b.path("action").asText()));
        categories(b.path("categories"));
        String scope = access.scope(), actor = access.actor();
        var old = records.receipt(scope, actor, id.toString());
        if (old != null) {
            check(parse(old).get("intent").equals(b));
            return receipt(uid, id);
        }
        long version = number(b.path("expectedVersion"));
        check(profiles.replace(uid, version, b.get("categories").toString()) == 1);
        var result =
                JsonNodeFactory.instance
                        .objectNode()
                        .put("domain", "user")
                        .put("commandId", id.toString())
                        .put("action", "INTERESTS")
                        .put("resourceId", "" + uid)
                        .put("before", "" + version)
                        .put("version", "" + (version + 1))
                        .put("state", "SUCCEEDED")
                        .put("updatedAt", java.time.Instant.now().toString());
        check(records.record(scope, actor, id.toString(), b.toString(), result.toString()) == 1);
        return result;
    }
}
