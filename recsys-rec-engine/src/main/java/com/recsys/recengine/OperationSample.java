package com.recsys.recengine;

import static com.recsys.platform.web.BusinessBody.*;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.*;

/** 批次由授权投影账号冻结，每批一个场景、一个用户窗口及完整可投目录。只做内存计算。 */
final class OperationSample {
    private final List<JsonNode> catalog = new ArrayList<>();
    final List<JsonNode> terms = new ArrayList<>();
    final String batch;
    final JsonNode source;

    OperationSample(String ref, JsonNode row) {
        batch = ref;
        source = row;
        input(row.path("catalog").isArray() && row.path("catalog").size() <= 100);
        Set<Long> ids = new HashSet<>();
        for (var item : row.get("catalog")) {
            input(
                    ids.add(number(item.path("id")))
                            && item.path("category").isTextual()
                            && item.path("pop").isNumber()
                            && item.get("pop").asDouble() > 0
                            && item.get("pop").asDouble() <= 1
                            && item.path("seen").isBoolean()
                            && item.path("tags").isArray());
            catalog.add(item);
        }
        // 仅接收经批准的聚合词表。拒绝用超时或过低频次推算零结果。
        for (var term : row.path("terms")) {
            if (term.path("approved").asBoolean(false) && number(term.path("completed")) >= 5) {
                input(
                        number(term.path("zero")) <= number(term.get("completed"))
                                && number(term.path("clicked")) <= number(term.get("completed")));
                input(term.path("word").isTextual() && !term.path("word").asText().isBlank());
                var copy = (com.fasterxml.jackson.databind.node.ObjectNode) term.deepCopy();
                terms.add(copy.retain("word", "completed", "clicked", "zero", "timeouts"));
            }
        }
        terms.sort(Comparator.comparingLong((JsonNode t) -> number(t.get("completed"))).reversed());
        input(terms.size() <= 100);
    }

    List<Long> ids() {
        return catalog.stream().map(x -> number(x.get("id"))).toList();
    }

    /** 搜索规则只允许从已披露的词改写至本批词典。 */
    void validate(boolean search, JsonNode config) {
        input(config.isObject());
        if (search) {
            input(
                    config.size() == 3
                            && Set.of("synonym", "correction", "manual")
                                    .contains(config.path("kind").asText())
                            && terms.stream()
                                    .anyMatch(t -> t.get("word").equals(config.get("word"))));
            boolean known = false;
            for (var word : source.path("dictionary"))
                if (word.equals(config.get("replacement"))) known = true;
            input(known);
        } else {
            input(
                    config.size() == 3
                            && number(config.path("hot")) <= 100
                            && Set.of("weighted", "novelty").contains(config.path("rank").asText())
                            && Set.of("none", "diversity")
                                    .contains(config.path("rerank").asText()));
        }
    }

    record Output(List<String> ids, Map<String, Double> metrics, String parsed) {}

    /** 同一批目录固定截取前三名，热度与标签两路互补；按类别首现稳定重排。 */
    Output execute(boolean search, JsonNode config, String query) {
        List<JsonNode> ranked = new ArrayList<>(catalog);
        String parsed = "";
        if (search) {
            var words = new LinkedHashSet<String>();
            words.add(query);
            if (query.equals(config.path("word").asText())) {
                if (!config.path("kind").asText().equals("synonym")) words.clear();
                words.add(config.path("replacement").asText());
            }
            parsed = String.join(" / ", words);
            ranked.removeIf(item -> score(item, words) == 0);
            ranked.sort(Comparator.comparingLong((JsonNode item) -> score(item, words)).reversed());
        } else {
            double hot = number(config.path("hot")) / 100.0;
            ranked.sort(
                    Comparator.comparingDouble(
                                    (JsonNode item) -> {
                                        double pop = item.get("pop").asDouble();
                                        double affinity =
                                                item.get("category").equals(source.get("interest"))
                                                        ? 1
                                                        : 0;
                                        return hot
                                                        * ("novelty"
                                                                        .equals(
                                                                                config.get("rank")
                                                                                        .asText())
                                                                ? 1 - pop
                                                                : pop)
                                                + (1 - hot) * affinity;
                                    })
                            .reversed());
            if ("diversity".equals(config.get("rerank").asText())) {
                Set<String> seen = new HashSet<>();
                List<JsonNode> rest = new ArrayList<>(), first = new ArrayList<>();
                for (var item : ranked)
                    (seen.add(item.get("category").asText()) ? first : rest).add(item);
                first.addAll(rest);
                ranked = first;
            }
        }
        var top = ranked.stream().limit(3).toList();
        double n = top.size();
        Map<String, Double> metrics = new LinkedHashMap<>();
        if (!catalog.isEmpty()) metrics.put("coverage", n / catalog.size());
        if (n > 0) {
            metrics.put(
                    "diversity", top.stream().map(i -> i.get("category")).distinct().count() / n);
            metrics.put("repeat", top.stream().filter(i -> i.get("seen").asBoolean()).count() / n);
            metrics.put(
                    "tail", top.stream().filter(i -> i.get("pop").asDouble() <= 0.1).count() / n);
            metrics.put(
                    "novelty",
                    top.stream()
                                    .mapToDouble(
                                            i -> -Math.log(i.get("pop").asDouble()) / Math.log(2))
                                    .sum()
                            / n);
        }
        return new Output(top.stream().map(i -> i.get("id").asText()).toList(), metrics, parsed);
    }

    private long score(JsonNode item, Set<String> words) {
        long matches = 0;
        for (var tag : item.get("tags")) if (words.contains(tag.asText())) matches++;
        return matches;
    }
}
