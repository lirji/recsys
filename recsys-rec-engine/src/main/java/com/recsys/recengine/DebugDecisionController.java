package com.recsys.recengine;

import com.recsys.common.feature.FeatureService;
import com.recsys.content.ContentService;
import com.recsys.rank.*;
import com.recsys.platform.security.ResourceAccess;
import com.recsys.common.error.ErrorCode;
import com.recsys.platform.web.PublicHttpException;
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
    private final ResourceAccess access;
    private final String scope;

    public DebugDecisionController(FeatureService features, ContentService content, RuleRankService rule,
                                   ObjectProvider<OnnxRankService> model, ResourceAccess access,
                                   @Value("${recsys.debug.decisions.test-user}") long subject,
                                   @Value("${recsys.feature.release}") String release) {
        scope = com.recsys.common.constant.FeatureRelease.parse(release).scope();
        this.access = access;
        this.features = features;
        this.content = content;
        this.rule = rule;
        this.model = model;
        if (subject <= 0) throw new IllegalArgumentException("隔离排序主体无效");
        this.subject = subject;
    }

    /** 输入仅为有序物品号数组。不可比较时仍保留可用侧，不转发推荐请求。 */
    @PostMapping(value = "/api/debug/decisions", params = "!mode", consumes = "application/json")
    public RankComparison.Result rank(jakarta.servlet.http.HttpServletRequest request) {
        return compare(DiagnosticRequest.candidates(DiagnosticRequest.read(request, null)));
    }

    /** 计算期间撤权或切换范围时，禁止返回任意一侧结果。 */
    public RankComparison.Result compare(List<Long> candidates) {
        authorize();
        var result = RankComparison.compare(subject, candidates, features, content, rule, model.getIfAvailable());
        authorize();
        return result;
    }

    private void authorize() {
        // 每次重查授权，绑定部署范围和固定测试主体，不沿用上次结果。
        if (!scope.equals(access.scope())) throw new PublicHttpException(ErrorCode.FORBIDDEN);
        access.require("observation", "rank-decision/" + subject, "view");
    }
}
