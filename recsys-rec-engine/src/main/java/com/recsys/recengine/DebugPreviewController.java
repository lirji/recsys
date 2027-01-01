package com.recsys.recengine;

import static com.recsys.platform.web.BusinessBody.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.recsys.content.persistence.mapper.BusinessMapper;
import com.recsys.platform.security.ResourceAccess;
import com.recsys.platform.web.DiagnosticWire;
import com.recsys.user.persistence.mapper.UserProfileMapper;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/** 冻结批次按兴趣标签匹配重排。无在线候选、实验、曝光、频控或投放依赖。 */
@RestController
@ConditionalOnProperty(
        name = {
            "recsys.business.preview",
            "recsys.business.versioned-interests",
            "recsys.debug.decisions.isolation-required",
            "recsys.security.enabled"
        },
        havingValue = "true")
public class DebugPreviewController {
    private final BusinessMapper batches;
    private final UserProfileMapper users;
    private final ResourceAccess access;

    public DebugPreviewController(
            BusinessMapper batches, UserProfileMapper users, ResourceAccess access) {
        this.batches = batches;
        this.users = users;
        this.access = access;
    }

    private List<String> rank(JsonNode rows, JsonNode interests) {
        Set<String> tags = new HashSet<>();
        interests.forEach(i -> tags.add(i.asText()));
        List<JsonNode> list = new ArrayList<>();
        rows.forEach(list::add);
        return list.stream()
                .sorted(Comparator.comparing(row -> !tags.contains(row.path("category").asText())))
                .map(row -> row.path("id").asText())
                .limit(10)
                .toList();
    }

    @PostMapping(value = DiagnosticWire.PREVIEW, produces = "application/json")
    @PreAuthorize("hasRole('ADMIN')")
    @Transactional(readOnly = true)
    public Map<String, Object> preview(HttpServletRequest request) {
        var body = DiagnosticRequest.preview(request);
        input(body != null && body.isObject() && body.size() == 3);
        long uid = number(body.path("userId"));
        access.require("console_user", "" + uid, "view");
        access.require("console_user", "" + uid, "diagnose");
        InterestCommands.categories(body.path("categories"));
        if (!batches.bound(access.scope()))
            throw new com.recsys.platform.web.PublicHttpException(
                    com.recsys.common.error.ErrorCode.FORBIDDEN);
        var user = parse(users.snapshot(uid));
        check(user.get("version").equals(body.get("expectedVersion")));
        var batch = parse(batches.batch(access.scope(), "PREVIEW", "interest-v1"));
        input(batch.isArray() && !batch.isEmpty() && batch.size() <= 100);
        return Map.of(
                "userId",
                "" + uid,
                "batch",
                "interest-v1",
                "version",
                user.get("version"),
                "before",
                rank(batch, user.path("categories")),
                "after",
                rank(batch, body.get("categories")));
    }
}
