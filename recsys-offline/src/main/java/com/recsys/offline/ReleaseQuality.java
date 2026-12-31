package com.recsys.offline;

import com.recsys.common.recall.RecallChannel;
import com.recsys.offline.persistence.mapper.jobs.ReleaseQualityMapper.Metric;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.recsys.offline.ReleaseAuditPlan.require;

/** release-v1 阈值随代码版本冻结，快照和调用方只可提供原始计数。 */
final class ReleaseQuality {
    static final String ALL = "ALL";
    static final long TTL = 900;
    static final long MAX_FEATURE_AGE = 6 * 86400;

    record Count(long numerator,long denominator) {}
    record Evidence(String source, long observedAt, long until, boolean known, Map<String,Count> counts) {}
    record Rule(String metric,String strategy,String direction,BigDecimal threshold,boolean required) {
        String key() { return metric + "/" + strategy; }
    }

    private ReleaseQuality() {}

    private static Rule min(String metric,String strategy,String threshold) {
        return new Rule(metric,strategy,"MIN",new BigDecimal(threshold),true);
    }

    /** 同一策略的所有必需项要全部通过，观测型独有贡献只展示、无统一下限。 */
    static List<Rule> rules(String source) {
        return switch (source) {
            case "DATASET" -> List.of(min("MOVIES",ALL,"1"),min("RATINGS",ALL,"1"));
            case "FEATURES" -> List.of(min("VERSION_MATCH",ALL,"1"),min("PARITY",ALL,"1"),
                    min("ITEM_NONDEFAULT",ALL,"0.95"),min("USER_NONDEFAULT",ALL,"0.95"),
                    new Rule("AGE_SECONDS",ALL,"MAX",BigDecimal.valueOf(MAX_FEATURE_AGE),true),
                    min("COVERAGE","I2I","0.50"),min("COVERAGE","U2U","0.90"),
                    min("COVERAGE","SWING","0.30"),min("COVERAGE","LEXICAL","1"));
            case "VECTORS" -> List.of(min("ITEM_INDEX","VECTOR","1"),min("USER_INDEX","VECTOR","1"));
            case "RECALL" -> List.of(min("ITEM_INDEX","TWO_TOWER","0.90"),min("ITEM_INDEX","MULTI_INTEREST","0.50"),
                    min("ITEM_INDEX","GRAPH","0.50"),min("USER_INDEX","GRAPH","0.80"),min("ITEM_INDEX","TIGER","0.90"));
            case "RUNTIME" -> {
                var rules = new ArrayList<>(List.of(min("MEMBER_MATCH","ONNX","1"),min("ADOPTION","ONNX","0.99"),
                        new Rule("FALLBACK","ONNX","MAX",new BigDecimal("0.01"),true)));
                for (RecallChannel channel : RecallChannel.values()) {
                    rules.add(min("ON_TIME",channel.name(),"0.90"));
                    rules.add(new Rule("UNIQUE_SHARE",channel.name(),"MIN",BigDecimal.ZERO,false));
                }
                yield List.copyOf(rules);
            }
            default -> throw new IllegalArgumentException("未识别的巡检步骤");
        };
    }

    /** 检查点重放不能只看两个比率。采用与回退必须恰好分完同一批请求，减法避免求和溢出。 */
    private static boolean reconciled(Map<String,Count> counts) {
        var adopted = counts.get("ADOPTION/ONNX");
        var fallback = counts.get("FALLBACK/ONNX");
        if (adopted == null || fallback == null) return adopted == null && fallback == null;
        return adopted.denominator == fallback.denominator && adopted.numerator >= 0 && fallback.numerator >= 0
                && adopted.denominator >= adopted.numerator
                && fallback.numerator == adopted.denominator - adopted.numerator;
    }

    /** 比较时保留原始整数并交叉相乘，禁止四舍五入后越过阈值。 */
    static List<Metric> evaluate(Evidence e, long window, long now) {
        require(e != null && e.observedAt>0 && e.until>0 && e.counts!=null && window>0 && window<=now);
        var rules = rules(e.source);
        require(rules.stream().map(Rule::key).toList().containsAll(e.counts.keySet()));
        var results = new ArrayList<Metric>();
        boolean balanced = reconciled(e.counts);
        for (Rule r : rules) {
            Count c = e.counts.getOrDefault(r.key(), new Count(0,0));
            long valid = Math.min(window + TTL, e.until);
            if ("AGE_SECONDS".equals(r.metric) && c.denominator==1 && c.numerator>=0 && c.numerator<=MAX_FEATURE_AGE) {
                valid = Math.min(valid, e.observedAt + MAX_FEATURE_AGE - c.numerator + 1);
            }
            String status;
            // 年龄是秒数，不能用任意分母稀释。缺测的 0/0 仍按 NO_DATA 处理。
            boolean badCount = "AGE_SECONDS".equals(r.metric)
                    ? c.denominator != 1 && (c.denominator != 0 || c.numerator != 0)
                    : c.numerator > c.denominator;
            if (!e.known || e.observedAt>now || c.numerator<0 || c.denominator<0 || badCount
                    || (!balanced && ("ADOPTION".equals(r.metric) || "FALLBACK".equals(r.metric)))) {
                status = "UNKNOWN";
            } else if (c.denominator==0) {
                status = "NO_DATA";
            } else if (valid<=now) {
                status = "STALE";
            } else {
                int compare = BigDecimal.valueOf(c.numerator).compareTo(r.threshold.multiply(BigDecimal.valueOf(c.denominator)));
                status = ("MIN".equals(r.direction) ? compare>=0 : compare<=0) ? "PASSED" : "BREACHED";
            }
            results.add(new Metric(r.metric,r.strategy,e.source,e.observedAt,valid,Math.max(0,c.numerator),
                    Math.max(0,c.denominator),r.direction,r.threshold,r.required,status));
        }
        return List.copyOf(results);
    }
}
