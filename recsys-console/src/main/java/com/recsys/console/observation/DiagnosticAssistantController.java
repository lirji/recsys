package com.recsys.console.observation;

import com.recsys.console.persistence.mapper.primary.ObservationMapper;
import com.recsys.platform.security.ResourceAccess;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.util.*;
import org.springframework.web.bind.annotation.*;
import java.util.*;
import static com.recsys.console.observation.ObservationGuard.*;

/** 仅对完整、单服务归属的调用树提取同期事实。发布记录不代表实例实际加载版本。 */
@RestController
@ConditionalOnProperty(prefix="recsys.console.observation", name={"traces","series","assistant"}, havingValue="true")
@PreAuthorize("hasRole('ADMIN')")
public class DiagnosticAssistantController {
    private final TraceController traces;
    private final MetricSeriesController series;
    private final ObservationMapper mapper;
    private final ResourceAccess access;

    public DiagnosticAssistantController(TraceController traces, MetricSeriesController series,
                                         ObservationMapper mapper, ResourceAccess access) {
        this.traces = traces;
        this.series = series;
        this.mapper = mapper;
        this.access = access;
    }

    record Evidence(String traceId, long rootStartMs, String service, long fromMs, long toMs,
                    ObservationMapper.Release release, double peakQps, double peakErrorRate) {}

    /** 固定使用请求开始前十五分钟。缺测、无流量、版本切换或权限变化时不返回结论。 */
    @GetMapping(value="/api/console/traces/{traceId}/evidence", produces="application/json")
    public Evidence evidence(@PathVariable String traceId, @RequestParam MultiValueMap<String,String> params) {
        parameters(params);
        var trace = traces.read(traceId, params);
        String service = singleService(trace);
        long end = trace.rootStartMs(), start = end - 900000;
        verify(start >= 0 && end <= System.currentTimeMillis());
        authorize(service);
        var release = baseline(service, start);
        var qps = series.read(service, "qps", start, end, new LinkedMultiValueMap<>());
        var errors = series.read(service, "errorRate", start, end, new LinkedMultiValueMap<>());
        double peak = peak(qps, service, "qps", start, end);
        double rate = peak(errors, service, "errorRate", start, end);
        verify(qps.points().stream().allMatch(p -> p.value() > 0));
        // 多次上游请求不能共用先前授权。回读清单和窗口内发布事件，排除并发变化。
        verify(trace.equals(traces.read(traceId, params)));
        authorize(service);
        verify(release.equals(baseline(service, start))
                && mapper.releases(access.scope(), service, start, end).isEmpty());
        return new Evidence(trace.traceId(), end, service, start, end, release, peak, rate);
    }

    private void authorize(String service) {
        for (String metric : List.of("qps", "errorRate")) access.require("metric", service+"-"+metric, "view");
    }

    private ObservationMapper.Release baseline(String service, long start) {
        var rows = mapper.baseline(access.scope(), service, start);
        verify(rows.size() == 1 && ID.matcher(rows.getFirst().version()).matches());
        return rows.getFirst();
    }

    private static double peak(MetricSeriesController.Series data, String service, String metric, long start, long end) {
        verify(service.equals(data.service()) && metric.equals(data.metric()) && data.fromMs()==start
                && data.toMs()==end && data.coverage()==1 && data.points().size()==61 && data.releases().isEmpty());
        double max = 0;
        for (int i=0; i<61; i++) {
            var p = data.points().get(i);
            verify(p.atMs()==start+i*15000L && p.value()!=null && Double.isFinite(p.value()) && p.value()>=0
                    && (!metric.equals("errorRate") || p.value()<=1));
            max = Math.max(max, p.value());
        }
        return max;
    }

    static String singleService(TraceController.Trace trace) {
        verify(!trace.truncated() && trace.spans().stream().filter(s -> s.parentId()==null).count()==1);
        var services = new HashSet<String>();
        var nodes = new HashMap<String,TraceController.Span>();
        for (var s : trace.spans()) {
            verify(nodes.put(s.spanId(),s)==null);
            switch (s.service()) {
                case "engine","recsys-rec-engine","recommendation" -> services.add("recommendation");
                case "ads","recsys-ad-serving" -> services.add("ads");
                default -> { /* 网关等辅助节点不单独推断指标归属。 */ }
            }
        }
        for (var node : nodes.values()) {
            int hops = 0;
            while (node.parentId()!=null) {
                node = nodes.get(node.parentId());
                verify(node!=null && ++hops < nodes.size());
            }
        }
        verify(services.size()==1);
        return services.iterator().next();
    }
}
