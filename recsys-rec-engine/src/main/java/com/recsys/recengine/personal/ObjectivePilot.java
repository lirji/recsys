package com.recsys.recengine.personal;

import com.recsys.common.constant.FeatureRelease;
import com.recsys.common.personal.PersonalIdentity;
import com.recsys.common.personal.PersonalSession;
import com.recsys.common.rank.RankedItem;
import com.recsys.content.Item;
import com.recsys.rank.MultiObjectivePolicy;
import com.recsys.rank.MultiObjectivePolicy.Heads;
import com.recsys.rank.MultiObjectivePolicy.Score;
import com.recsys.rank.ObjectiveModel;
import com.recsys.recengine.rerank.RerankCandidate;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.*;

/** 只面向隔离本人信息流。独立版本必须与特征来源、授权条目以及实际验收模型一致。 */
@Component
@ConditionalOnProperty(name="recsys.personal.objectives.enabled",havingValue="true")
public final class ObjectivePilot implements AutoCloseable {
    private final String scope;
    private final String pin;
    private final ObjectiveModel model;
    private final MeterRegistry metrics;

    /** 摘要来自运行环境。模型失效只禁用整个多目标组，原有排序仍能服务。 */
    public ObjectivePilot(@Value("${recsys.integration.scope:}") String scope,
                          @Value("${recsys.personal.objectives.directory:}") String dir,
                          @Value("${recsys.personal.objectives.sha256:}") String pin,
                          @Value("${recsys.feature.release:}") String release,
                          @Value("${recsys.personal.verified:false}") boolean verified,
                          StringRedisTemplate redis,MeterRegistry metrics) {
        if(verified || !pin.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("多目标试点来源或版本不符");
        }
        this.scope=scope;
        this.pin=pin;
        this.metrics=metrics;
        ObjectiveModel loaded=null;
        try {
            // 特征代无效或错域时禁用整个组，不在构造阶段阻断原融合。
            var generation=FeatureRelease.parse(release);
            if(!scope.equals(generation.scope())) throw new IllegalArgumentException("特征版本不符");
            String meta=redis.opsForValue().get(generation.manifest());
            if(FeatureRelease.validManifest(meta)) {
                loaded=ObjectiveModel.open(Path.of(dir),pin,scope,release,meta.split("[|]")[1]);
            }
        } catch(Exception invalid) {
            org.slf4j.LoggerFactory.getLogger(getClass()).warn("多目标模型不可用，回到完整基线，类型={}",invalid.getClass().getSimpleName());
        }
        this.model=loaded;
        metrics.counter("recsys.objectives.load","outcome",loaded==null?"unavailable":"ready").increment();
    }

    String pin() { return pin; }

    /** 只有用户允许且同步的当前会话可提供疲劳信号，按不同物品计，同类五件封顶。 */
    Target target(PersonalIdentity person,PersonalSession.Snapshot signals,long now) {
        if(!scope.equals(person.scope())) throw new IllegalArgumentException("多目标试点范围不符");
        Map<String,Double> fatigue=new HashMap<>();
        if(signals!=null && signals.active() && signals.expiresAt()>now) {
            for(var point:signals.recent()) {
                if(point.occurredMs()<=now && point.category()!=null) {
                    fatigue.merge(point.category(),.2,(a,b)->Math.min(1,a+b));
                }
            }
        }
        return new Target(pin,model==null?null:model.policy(),model==null?null:model::predict,Map.copyOf(fatigue),metrics);
    }

    @FunctionalInterface interface Predictor { Map<Long,Heads> predict(List<RankedItem> items) throws Exception; }

    /** 回退保留原基线列表和全部约束，不能用其余预测头填补缺列。 */
    public record Decision(String manifest,String outcome,Map<Long,Score> scores) {
        public Decision {
            scores=Map.copyOf(scores);
            if(!manifest.matches("[0-9a-f]{64}") || !Set.of("APPLIED","NOT_READY","INCOMPLETE","FAILED").contains(outcome)
                    || "APPLIED".equals(outcome)==scores.isEmpty()) throw new IllegalArgumentException("目标证据不完整");
        }
        /** 只有完整目标组才允许替换基线。 */
        public boolean applied() { return "APPLIED".equals(outcome); }
    }

    /** 每次计算只读一个固定版本。打分与基线候选须一一对应，硬限制在候选生成阶段已执行。 */
    public record Target(String pin,MultiObjectivePolicy policy,Predictor predictor,Map<String,Double> fatigue,MeterRegistry metrics) {
        /** 预估批次与准入候选完全匹配时一次性计算全部贡献。 */
        public Decision evaluate(List<RankedItem> rows,Map<Long,Item> items,Set<Long> seen) {
            if(policy==null || predictor==null) return result("NOT_READY",Map.of());
            if(rows==null || rows.isEmpty() || seen==null) return result("INCOMPLETE",Map.of());
            try {
                var predictions=predictor.predict(rows);
                var scores=new HashMap<Long,Score>();
                if(predictions.size()!=rows.size()) return result("INCOMPLETE",Map.of());
                for(var row:rows) {
                    var content=items.get(row.itemId());
                    var h=predictions.get(row.itemId());
                    if(h==null || content==null || content.itemId()!=row.itemId() || scores.containsKey(row.itemId())) {
                        return result("INCOMPLETE",Map.of());
                    }
                    var cat=content.category();
                    double value=cat==null || cat.isBlank()?0:fatigue.getOrDefault(PersonalSession.category(cat),0d);
                    scores.put(row.itemId(),policy.score(h,seen.contains(row.itemId()),value));
                }
                return result("APPLIED",scores);
            } catch(Exception failure) {
                if(failure instanceof InterruptedException) Thread.currentThread().interrupt();
                return result("FAILED",Map.of());
            }
        }

        private Decision result(String status,Map<Long,Score> scores) {
            metrics.counter("recsys.objectives.served","outcome",status).increment();
            return new Decision(pin,status,scores);
        }

        /** 已经过本人偏好调整并排序的列表，硬上限优先于通用重排器的补齐逻辑。 */
        public List<RerankCandidate> cap(List<RerankCandidate> sorted,Map<Long,Item> catalog) {
            var counts=new HashMap<String,Integer>();
            return sorted.stream().filter(row->counts.merge(catalog.get(row.itemId()).category(),1,Integer::sum)
                    <=policy.categoryLimit()).toList();
        }
    }

    /** 销毁实例时释放非共享原生会话。 */
    @Override @jakarta.annotation.PreDestroy public void close() throws Exception {
        if(model!=null) model.close();
    }
}
