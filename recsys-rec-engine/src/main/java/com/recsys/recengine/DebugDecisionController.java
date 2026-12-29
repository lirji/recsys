package com.recsys.recengine;

import com.recsys.common.feature.FeatureService;
import com.recsys.content.ContentService;
import com.recsys.rank.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/** 独立隔离环境的固定测试用户。请求不能指定主体、切换计费或任意选择算法。 */
@RestController
@ConditionalOnProperty(name = {"recsys.debug.decisions.enabled", "recsys.security.enabled"}, havingValue = "true")
@PreAuthorize("hasRole('ADMIN')")
public class DebugDecisionController {
    private final FeatureService features;
    private final ContentService content;
    private final RuleRankService rule;
    private final ObjectProvider<OnnxRankService> model;
    private final long subject;

    public DebugDecisionController(FeatureService features, ContentService content, RuleRankService rule,
                                   ObjectProvider<OnnxRankService> model,
                                   @Value("${recsys.debug.decisions.test-user}") long subject,
                                   @Value("${recsys.feature.release}") String release) {
        com.recsys.common.constant.FeatureRelease.parse(release);
        this.features = features;
        this.content = content;
        this.rule = rule;
        this.model = model;
        this.subject = subject;
    }

    /** 输入仅为有序物品号数组。不可比较时仍保留可用侧，不转发推荐请求。 */
    @PostMapping(value = "/api/debug/decisions", consumes = "application/json")
    public RankComparison.Result compare(@RequestBody List<Long> candidates) {
        return RankComparison.compare(subject, candidates, features, content, rule, model.getIfAvailable());
    }
}
