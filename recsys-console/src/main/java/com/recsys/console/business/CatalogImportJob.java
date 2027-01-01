package com.recsys.console.business;

import static com.recsys.platform.web.BusinessBody.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.recsys.content.persistence.mapper.BusinessMapper;

import java.util.*;

/** CATALOG_IMPORT 只接受批准的新增行。每个已确认步骤在调用方事务内推进一个检查点。 */
final class CatalogImportJob {
    static final String PIPELINE = "CATALOG_IMPORT";
    private final BusinessMapper db;

    CatalogImportJob(BusinessMapper db) {
        this.db = db;
    }

    record Plan(
            String ref,
            String digest,
            int total,
            int position,
            String state,
            List<String> errors) {}

    private JsonNode batch(String scope, String ref) {
        input(ref.matches("[a-zA-Z0-9_-]{1,64}"));
        var rows = parse(db.batch(scope, "IMPORT", ref));
        input(rows.isArray() && !rows.isEmpty() && rows.size() <= 100);
        return rows;
    }

    Plan inspect(String scope, String actor, String ref) {
        var rows = batch(scope, ref);
        var digest = BusinessQuery.digest(scope + "|" + ref + "|insert-v1|" + rows);
        var raw = db.checkpoint(scope, ref);
        var prior = raw == null ? null : parse(raw);
        if (prior != null)
            check(
                    actor.equals(prior.path("owner_id").asText())
                            && digest.equals(prior.path("digest").asText()));
        int offset = prior == null ? 0 : prior.get("position").asInt();
        var seen = new HashSet<Long>();
        List<String> errors = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            var row = rows.get(i);
            try {
                long id = number(row.path("id"));
                input(id > 0 && seen.add(id) && row.size() == 3);
                for (String key : List.of("title", "category"))
                    input(
                            row.path(key).isTextual()
                                    && !row.get(key).asText().isBlank()
                                    && row.get(key).asText().length() <= 200);
                if (i >= offset && db.exists(id)) errors.add("第 " + (i + 1) + " 行 · 物料已存在");
            } catch (com.recsys.platform.web.PublicHttpException e) {
                errors.add("第 " + (i + 1) + " 行 · 重复编号或字段不合法");
            }
        }
        return new Plan(
                ref,
                digest,
                rows.size(),
                offset,
                prior == null ? "READY" : prior.get("state").asText(),
                errors);
    }

    void step(
            String scope,
            String actor,
            String ref,
            String action,
            JsonNode body,
            ObjectNode result) {
        var plan = inspect(scope, actor, ref);
        int n = plan.position();
        check(
                plan.digest().equals(body.path("digest").asText())
                        && n == number(body.path("expectedVersion")));
        check(action.equals("RUN") ? plan.state().equals("READY") : plan.state().equals("PAUSED"));
        String state = "CANCELLED";
        if (!action.equals("CANCEL")) {
            check(plan.errors().isEmpty());
            var row = batch(scope, ref).get(n);
            check(
                    db.append(
                                    number(row.get("id")),
                                    row.get("title").asText(),
                                    row.get("category").asText())
                            == 1);
            result.put("itemId", row.get("id").asText());
            state = ++n == plan.total() ? "SUCCEEDED" : "PAUSED";
        }
        check(db.advance(scope, ref, plan.digest(), actor, n, state) == 1);
        result.put("state", state).put("version", Integer.toString(n)).put("pipeline", PIPELINE);
    }
}
