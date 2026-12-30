package com.recsys.recengine;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.recsys.ad.AdMixer;
import com.recsys.ad.AdProperties;
import com.recsys.ad.DiagnosticAuction;
import com.recsys.common.ad.*;
import com.recsys.common.dto.RecommendItem;
import com.recsys.common.error.ErrorCode;
import com.recsys.platform.web.PublicHttpException;
import com.recsys.common.recall.RecallChannel;
import com.recsys.common.recall.RecallItem;
import com.recsys.recall.channel.NeighborRecall;
import com.recsys.rank.RankProperties;
import com.recsys.rank.RuleRankService;
import com.recsys.recengine.rerank.*;
import java.util.*;
import static com.recsys.recengine.DiagnosticRequest.require;
import static com.recsys.recengine.DiagnosticSnapshotReader.*;

/** 只在已登记的合成快照上计算。用户输入不得构造策略类、读取路径或报价。 */
final class DiagnosticComparisons {
    record Stage(String name, double elapsedMs) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Side(String requested, String served, String status, String reason, String artifact, String inputDigest,
                List<Stage> stages, List<Map<String,Object>> items) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Batch(UUID batchId, String mode, String revision, long observedAt, String inputDigest,
                 String preRankDigest, List<Side> sides, boolean comparable, List<String> reasons, Object diff) {}
    record Change(String itemId, int positionA, int positionB, int delta) {}

    static void fields(JsonNode node, String... names) {
        require(node.isObject() && node.size() == names.length);
        for (String key : names) require(node.has(key));
    }

    static String text(JsonNode node, String key) {
        require(node.hasNonNull(key) && node.get(key).isTextual() && !node.get(key).textValue().isBlank());
        return node.get(key).textValue();
    }

    /** 冻结输入后分别运行两侧，完整排序差在截断之前计算。 */
    static Batch compare(DiagnosticAccess.Grant grant, JsonNode body) {
        boolean fixed = body.has("candidateIds");
        if (fixed) fields(body,"mode","revision","scene","fixtureRef","size","sides","candidateIds");
        else fields(body,"mode","revision","scene","fixtureRef","size","sides");
        String mode = text(body,"mode"), scene = text(body,"scene"), revision = text(body,"revision");
        if (!grant.capabilities().revision().equals(revision)) throw new PublicHttpException(ErrorCode.CONFLICT);
        var option = grant.select(mode,scene,text(body,"fixtureRef"));
        boolean rank = mode.equals("RANK"), recall = mode.equals("RECALL");
        var sides = body.get("sides");
        require(sides.isArray() && sides.size() == (rank || recall ? 2 : 1));
        var ids = IDS;
        if (fixed) {
            JsonNode array = body.get("candidateIds");
            require(rank && array.isArray() && array.size() >= 2 && array.size() <= 100);
            var unique = new LinkedHashSet<Long>();
            for (var id : array) {
                require(id.isTextual() && id.textValue().matches("[1-9][0-9]{0,18}"));
                try {
                    long value = Long.parseLong(id.textValue());
                    require(IDS.contains(value) && unique.add(value));
                } catch (NumberFormatException invalid) {
                    throw new PublicHttpException(ErrorCode.BAD_REQUEST);
                }
            }
            ids = List.copyOf(unique);
        }
        require(body.get("size").isInt());
        int size = body.get("size").intValue();
        require(size > 0 && size <= ids.size());
        var strategies = new ArrayList<String>();
        for (JsonNode side : sides) {
            if (rank || mode.equals("NATURAL")) {
                fields(side,"rank","rerank");
                require(option.ranks().contains(text(side,"rank")) && option.reranks().contains(text(side,"rerank")));
                strategies.add(text(side,"rank") + "/" + text(side,"rerank"));
            } else if (recall) {
                fields(side,"channel");
                require(option.channels().contains(text(side,"channel")));
                strategies.add(text(side,"channel"));
            } else {
                fields(side,"scenarioRef");
                require(option.scenarioRefs().contains(text(side,"scenarioRef")));
                strategies.add(text(side,"scenarioRef"));
            }
        }
        require(new HashSet<>(strategies).size() == strategies.size());
        var snapshot = read(scene, ids);
        var input = digest(List.of(snapshot.digest(), mode, size, fixed));
        if (recall) return recallBatch(revision,input,strategies,size,INDEX);
        var results = new ArrayList<Side>();
        var full = new ArrayList<List<Map<String,Object>>>();
        for (String strategy : strategies) {
            long start = System.nanoTime();
            List<Map<String,Object>> items = switch (mode) {
                case "ADS" -> auction();
                case "FEED" -> mix(snapshot, size);
                default -> natural(snapshot, strategy).stream().map(i -> organic(i.itemId(), i.score())).toList();
            };
            full.add(items);
            var rows = new ArrayList<Map<String,Object>>();
            for (var item : items.stream().limit(size).toList()) {
                var row = new TreeMap<>(item);
                row.put("position", rows.size()+1);
                rows.add(Map.copyOf(row));
            }
            var stage = new Stage(fixed ? "FIXED" : mode, (System.nanoTime()-start)/1_000_000d);
            results.add(new Side(strategy,strategy,rows.isEmpty() ? "EMPTY" : "OK",null,VERSION,input,
                    List.of(stage),List.copyOf(rows)));
        }
        Object diff = rank ? difference(full.getFirst(), full.getLast(), true) : null;
        return new Batch(UUID.randomUUID(),mode,revision,System.currentTimeMillis(),input,rank ? snapshot.digest() : null,
                List.copyOf(results),diff != null,List.of("SYNTHETIC", mode.equals("FEED") ? "POSITIONS_ONLY" :
                mode.equals("ADS") ? "SINGLE_SLOT_CPC" : "FROZEN_INPUT"),diff);
    }

    private static Map<String,Object> organic(long id, double score) {
        return Map.of("itemId",Long.toString(id),"score",score);
    }

    private static Map<String,Object> simulated(long id) {
        return Map.of("fixtureItemRef","ad-"+id,"simulated",true);
    }

    /** 两侧共享不可变种子和倒排。未提供种子分片时保留正常侧，禁止用空集代替失败。 */
    static Batch recallBatch(String revision, String input, List<String> strategies, int size,
                             Map<String,Map<Long,List<Hit>>> index) {
        var sides = strategies.stream().map(s -> recall(s,input,size,index.get(s))).toList();
        boolean comparable = sides.stream().allMatch(s -> s.status.equals("OK") || s.status.equals("EMPTY"));
        Object diff = comparable ? difference(sides.getFirst().items,sides.getLast().items,false) : null;
        return new Batch(UUID.randomUUID(),"RECALL",revision,System.currentTimeMillis(),input,null,sides,
                comparable,List.of("SYNTHETIC","FROZEN_INPUT"),diff);
    }

    private static Side recall(String strategy, String input, int size, Map<Long,List<Hit>> index) {
        long start = System.nanoTime();
        String reason = null;
        for (long seed : SEEDS) {
            var neighbors = index == null ? null : index.get(seed);
            if (neighbors == null) {
                reason = "MISSING_INDEX";
                break;
            }
            double previous = Double.POSITIVE_INFINITY;
            var seen = new HashSet<Long>();
            for (var hit : neighbors) {
                if (!IDS.contains(hit.itemId()) || !seen.add(hit.itemId())
                        || !Double.isFinite(hit.score()) || hit.score() > previous) {
                    reason = "INVALID_INDEX";
                    break;
                }
                previous = hit.score();
            }
            if (reason != null) break;
        }
        if (reason != null)
            return new Side(strategy,"none","UNAVAILABLE",reason,null,input,
                    List.of(new Stage("RECALL",(System.nanoTime()-start)/1_000_000d)),List.of());
        var merged = NeighborRecall.collect(RecallChannel.valueOf(strategy), SEEDS, QUOTA,
                (seed,limit,accept) -> index.get(seed).stream().limit(limit)
                        .forEach(hit -> accept.accept(hit.itemId(),hit.score())));
        merged.sort(Comparator.comparingDouble(RecallItem::recallScore).reversed().thenComparingLong(RecallItem::itemId));
        var rows = new ArrayList<Map<String,Object>>();
        for (var hit : merged.stream().limit(size).toList())
            rows.add(Map.of("itemId",Long.toString(hit.itemId()),"score",hit.recallScore(),"position",rows.size()+1));
        return new Side(strategy,strategy,rows.isEmpty() ? "EMPTY" : "OK",null,digest(index),input,
                List.of(new Stage("RECALL",(System.nanoTime()-start)/1_000_000d)),List.copyOf(rows));
    }

    /** 固定候选不能触发规则服务的缺特征默认值，也不能把非法策略当成多样性重排。 */
    static List<RecommendItem> natural(Snapshot snapshot, String strategy) {
        Reranker reranker = switch (strategy) {
            case "v1/none" -> new NoopReranker();
            case "v1/diversity" -> new DiversityReranker(new RecEngineProperties());
            default -> throw new PublicHttpException(ErrorCode.BAD_REQUEST);
        };
        for (long id : snapshot.ids()) {
            var item = snapshot.items().get(id);
            var fields = snapshot.features().get(id);
            if (item == null || item.itemId() != id || item.category() == null || fields == null
                    || !Double.isFinite(fields.getOrDefault("item_pop_norm",Double.NaN))
                    || !Double.isFinite(fields.getOrDefault("item_avg_rating",Double.NaN)))
                throw new PublicHttpException(ErrorCode.SERVICE_UNAVAILABLE);
        }
        var weights = new RankProperties.Weights();
        weights.setPopularity(0.3);
        weights.setProfileMatch(0.5);
        var ranked = RuleRankService.scoreFrozen(snapshot.ids(), PROFILE, snapshot.features(), snapshot.items(), weights);
        var candidates = ranked.stream().map(r -> new RerankCandidate(r.itemId(),r.score())).toList();
        var in = new RerankInput(candidates.size(),Map.of(),snapshot.items(),Map.of("maxSameCategory","1"));
        var result = reranker.rerank(candidates,in);
        var remaining = new HashSet<>(snapshot.ids());
        for (var row : result) {
            if (!remaining.remove(row.itemId()) || !Double.isFinite(row.score()))
                throw new PublicHttpException(ErrorCode.SERVICE_UNAVAILABLE);
        }
        if (!remaining.isEmpty()) throw new PublicHttpException(ErrorCode.SERVICE_UNAVAILABLE);
        return result;
    }

    private static List<Map<String,Object>> auction() {
        return DiagnosticAuction.winningPrice(2_000_000,0.2,1_000_000,0.15) > 0 ? List.of(simulated(101)) : List.of();
    }

    /** 仅复用位置算法。虚拟广告没有真实广告号、广告主、创意、价格或令牌。 */
    private static List<Map<String,Object>> mix(Snapshot snapshot, int size) {
        var ads = List.of(101L,102L).stream().map(id -> new SponsoredAd(0,id,0,0,"",AdChannel.HOT_AD,
                0,0,0,0,0,0,0,0,0,"CPC")).toList();
        var props = new AdProperties();
        props.getAdLoad().setSlots(List.of(2,6));
        return new AdMixer(props).mix(natural(snapshot,"v1/none"),ads,size).stream()
                .map(i -> i.ad() ? simulated(i.itemId()) : organic(i.itemId(),i.score())).toList();
    }

    private static Object difference(List<Map<String,Object>> left, List<Map<String,Object>> right, boolean rank) {
        var a = left.stream().map(row -> (String) row.get("itemId")).toList();
        var b = right.stream().map(row -> (String) row.get("itemId")).toList();
        if (rank) {
            require(a.size() == b.size() && a.containsAll(b));
            return a.stream().map(id -> new Change(id,a.indexOf(id)+1,b.indexOf(id)+1,a.indexOf(id)-b.indexOf(id))).toList();
        }
        int common = (int) a.stream().filter(b::contains).count();
        int union = a.size()+b.size()-common;
        var counts = new TreeMap<String,Object>();
        counts.put("intersection",common);
        counts.put("onlyA",a.size()-common);
        counts.put("onlyB",b.size()-common);
        counts.put("union",union);
        counts.put("jaccard",union == 0 ? null : (double) common/union);
        return counts;
    }
}
