package com.recsys.recengine.personal;

import com.recsys.common.personal.PersonalSession;
import com.recsys.common.personal.PersonalSession.Snapshot;
import java.util.HashMap;
import java.util.Map;
import static com.recsys.common.personal.PersonalSession.*;

/** 会话增益按事件时间衰减。分母保留最低证据量，防止唯一一次旧点击被归一化为最高增益。 */
public record SessionInterestScorer(Map<String,Double> boosts) {
    public static final SessionInterestScorer NONE=new SessionInterestScorer(Map.of());
    public SessionInterestScorer {
        boosts=Map.copyOf(boosts);
        if(boosts.values().stream().anyMatch(v->!Double.isFinite(v) || v<0 || v>MAX_GAIN)) {
            throw new IllegalArgumentException("会话增益超限");
        }
    }

    /** 固定本次计算时钟，点击、有效停留和播放进度各自有上限。 */
    public static SessionInterestScorer from(Snapshot s,long now) {
        if(s==null || !s.active() || now<s.openedAt() || now>=s.expiresAt()) return NONE;
        var values=new HashMap<String,Double>();
        double total=0;
        for(var point:s.recent()) {
            if(point.category()==null || point.occurredMs()>now) continue;
            double weight=(point.clicked()?1:0)+Math.min(1d,point.dwellMs()/15000d)+Math.min(1d,point.playMs()/30000d);
            double score=weight*Math.exp(-Math.log(2d)*(now-point.occurredMs())/HALF_LIFE_MS);
            values.merge(point.category(),score,Double::sum);
            total+=score;
        }
        double normalizer=Math.max(3d,total);
        values.replaceAll((key,value)->Math.min(MAX_GAIN,MAX_GAIN*value/normalizer));
        return new SessionInterestScorer(values);
    }

    /** 只加有限相对增益，零分、未知类目与空投影保持原分，硬屏蔽在调用前完成。 */
    public double apply(double score,String category) {
        if(boosts.isEmpty() || category==null || category.isBlank()) return score;
        double gain=boosts.getOrDefault(PersonalSession.category(category),0d);
        return score+Math.abs(score)*gain;
    }
}
