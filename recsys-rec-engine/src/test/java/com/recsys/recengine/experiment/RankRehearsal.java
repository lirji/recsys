package com.recsys.recengine.experiment;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.recsys.common.feature.FeatureService;
import com.recsys.content.ContentService;
import com.recsys.rank.RankProperties;
import com.recsys.rank.RuleRankService;
import com.recsys.recall.PublishedVectorIndex;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import java.util.Optional;
import com.lrj.authz.protocol.AuthzEngine;
import com.lrj.authz.protocol.ResourceRef;
import com.lrj.authz.protocol.SubjectRef;
import com.recsys.platform.security.ResourceAccess;
import com.recsys.rank.OnnxRankService;
import com.recsys.rank.RankRouter;
import com.recsys.recall.MultiChannelRecallService;
import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletResponse;
import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 仅在测试类路径装载。普通请求走实际引擎；故障由独占挂载文件触发，HTTP 无法启用。 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name="rank.rehearsal", havingValue="true")
public class RankRehearsal {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static boolean fault(String name) {
        return Files.exists(Path.of(System.getenv("FAULT_DIR"), name));
    }

    /** 隔离关系夹具仅授予当前实验三个动作和 24 个隔离样本的正常推荐，网关和下游认证照常执行。 */
    @Bean @Primary
    AuthzEngine rehearsalPermissions() {
        return (AuthzEngine) Proxy.newProxyInstance(AuthzEngine.class.getClassLoader(),
                new Class<?>[]{AuthzEngine.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "check" -> !fault("revoked") && SubjectRef.user("reviewer").equals(args[0])
                            && (Set.of("view", "apply", "rollback").contains(args[1])
                            && ResourceRef.of("experiment", ResourceAccess.objectId("local48", "current")).equals(args[2])
                            || "deliver".equals(args[1]) && java.util.stream.IntStream.rangeClosed(1, 24)
                            .anyMatch(id -> ResourceRef.of("console_user",
                                    ResourceAccess.objectId("local48", Integer.toString(id))).equals(args[2])));
                    case "toString" -> "isolated-rank";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> throw new UnsupportedOperationException();
                });
    }

    /** 在负载均衡后标识实际接流进程。 */
    @Bean
    Filter rehearsalInstance() {
        return (request, response, chain) -> {
            ((HttpServletResponse) response).setHeader("X-Rehearsal-Instance",
                    System.getenv("RECSYS_EXPERIMENT_VERSIONS_INSTANCE"));
            chain.doFilter(request, response);
        };
    }

    /** 参考组与真实交付分别记录。只输出测试候选编号、原始排序分及决策。 */
    @Bean
    static BeanPostProcessor rehearsalScoring() {
        return new BeanPostProcessor() {
            @Override public Object postProcessAfterInitialization(Object bean, String name) {
                if (!(bean instanceof RankRouter || bean instanceof OnnxRankService
                        || bean instanceof MultiChannelRecallService)) return bean;
                var proxy = new ProxyFactory(bean);
                proxy.setProxyTargetClass(true);
                proxy.addAdvice((MethodInterceptor) call -> {
                    String method = call.getMethod().getName();
                    if (bean instanceof RankRouter && method.equals("evidenceEnabled") && fault("cache")) return false;
                    if (bean instanceof OnnxRankService && method.equals("rank") && fault("empty-model")) return List.of();
                    if (bean instanceof OnnxRankService && method.equals("isReady") && fault("unavailable")
                            && org.springframework.web.context.request.RequestContextHolder.getRequestAttributes() != null) return false;
                    if (bean instanceof MultiChannelRecallService && method.equals("recall") && fault("empty-recall")) return List.of();
                    Object result = call.proceed();
                    if (result instanceof RankRouter.Decision d) {
                        var scores = d.items().stream().map(row -> List.of(row.itemId(), row.score())).toList();
                        System.out.println("REHEARSAL " + JSON.writeValueAsString(Map.of(
                                "user", call.getArguments()[0], "requested", d.requested(), "served", d.served(),
                                "reason", d.reason(), "scores", scores, "artifact", String.valueOf(d.artifact()))));
                    }
                    return result;
                });
                return proxy.getProxy();
            }
        };
    }

    /** 单独执行参考候选，先于业务窗口取基线。 */
    @Bean
    ApplicationRunner rehearsalProbe(RankRouter router, ObjectProvider<OnnxRankService> models,
                                     RankProperties properties, RuleRankService rule, ContentService content,
                                     FeatureService features, StringRedisTemplate redis, Optional<PublishedVectorIndex> index) {
        return args -> {
            var sample = JSON.readValue(Path.of(System.getenv("RECSYS_RANK_PROBE_FILE")).toFile(), RankAdmission.Sample.class);
            // 隔离的新准入对象复用本进程真实特征、目录和模型。重新计算测试探针摘要，排除仅靠摘要拦截。
            if (models.getObject().isReady()) {
                var file = Files.createTempFile("rank-mutated", ".json");
                try {
                    for (String mutation : List.of("control", "scope", "old", "duplicate", "flat", "score", "digest")) {
                        ObjectNode row = JSON.valueToTree(sample);
                        var expected = row.withArray("expected");
                        switch (mutation) {
                            case "scope" -> row.put("scope", "other");
                            case "old" -> row.put("release", System.getenv("OLD_RELEASE"));
                            case "duplicate" -> ((ObjectNode)expected.get(1)).put("item", expected.get(0).get("item").asLong());
                            case "flat" -> expected.forEach(e -> ((ObjectNode)e).put("score", 0.5));
                            case "score" -> ((ObjectNode)expected.get(0)).put("score", 0.9);
                        }
                        String json = JSON.writeValueAsString(row);
                        Files.writeString(file, json);
                        var probe = new RankAdmission(models, properties, rule, content, features, redis, index,
                                file.toString(), mutation.equals("digest") ? "0".repeat(64) : VersionPayload.digest(json),
                                sample.release());
                        var state = probe.inspect("local48").state();
                        if (state != (mutation.equals("control") ? RankAdmission.State.READY : RankAdmission.State.INVALID))
                            throw new IllegalStateException(mutation + " " + state);
                        System.out.println("ADMISSION " + mutation + " " + state);
                    }
                } finally {
                    Files.deleteIfExists(file);
                }
            }
            router.rankWithEvidence(sample.user(), sample.expected().stream().map(RankAdmission.Expected::item).toList(),
                    "feed", "onnx");
        };
    }
}
