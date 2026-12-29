package com.recsys.console.observation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.console.persistence.mapper.primary.ObservationMapper;
import com.recsys.console.system.SystemMetricsProperties;
import com.recsys.platform.security.ResourceAccess;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static com.recsys.console.observation.ObservationGuard.*;

/** 仅运行批准的单序列模板，避免把多实例聚合错误和缺测解读为零。 */
@RestController
@ConditionalOnProperty(name="recsys.console.observation.series", havingValue="true")
@PreAuthorize("hasRole('ADMIN')")
public class MetricSeriesController {
    private final ObservationMapper mapper;
    private final ResourceAccess access;
    private final ObservationSettings settings;
    private final BoundedSource prometheus;

    public MetricSeriesController(ObservationSettings settings, SystemMetricsProperties metrics,
                                  ObservationMapper mapper, ResourceAccess access, ObjectMapper json) {
        this.mapper = mapper;
        this.access = access;
        this.settings = settings;
        this.prometheus = new BoundedSource(metrics.getPrometheusUrl(), json);
    }

    record Point(long atMs, Double value) {}
    record Series(String service, String metric, long fromMs, long toMs, int stepSec, String unit,
                  String source, double coverage, List<Point> points, List<ObservationMapper.Release> releases,
                  ObservationMapper.Slo slo) {}

    /** 按环境、服务、指标逐项准入，模板输出为协议单位（分位时延以毫秒计）。 */
    @GetMapping(value="/api/console/system/series",produces="application/json")
    public Series read(@RequestParam String service, @RequestParam String metric, @RequestParam long fromMs,
                       @RequestParam long toMs, @RequestParam MultiValueMap<String,String> params) {
        parameters(params, "service", "metric", "fromMs", "toMs");
        input(Set.of("recommendation", "ads").contains(service));
        String unit = switch (metric) {
            case "qps" -> "qps";
            case "errorRate","saturation" -> "ratio";
            case "p95","p99" -> "ms";
            default -> throw new IllegalArgumentException();
        };
        window(fromMs, toMs);
        int step = switch ((int)(toMs - fromMs)) {
            case 900000 -> 15;
            case 3600000 -> 60;
            case 86400000 -> 300;
            default -> throw new IllegalArgumentException();
        };
        String key = service + "-" + metric;
        access.require("metric", key, "view");
        String query = settings.queries().get(key);
        verify(query != null && !query.isBlank());
        var response = prometheus.fetch("/api/v1/query_range?query=" + URLEncoder.encode(query, StandardCharsets.UTF_8)
                + "&start=" + BigDecimal.valueOf(fromMs,3).toPlainString()
                + "&end=" + BigDecimal.valueOf(toMs,3).toPlainString() + "&step=" + step, false);
        var points = parse(response, fromMs, toMs, step, "ratio".equals(unit));
        double coverage = points.stream().filter(p -> p.value()!=null).count() / (double)points.size();
        verify(mapper.ready(access.scope(),"release",service));
        var releases = mapper.releases(access.scope(),service,fromMs,toMs);
        verify(releases.size() <= 100 && releases.stream().allMatch(r -> ID.matcher(r.version()).matches()));
        var slo = mapper.slo(access.scope(),service,metric,fromMs,toMs,coverage);
        verify(mapper.audit(access.scope(),access.actor(),"series",key,null,null,null,"ALLOW") == 1);
        return new Series(service,metric,fromMs,toMs,step,unit,"prometheus",coverage,points,releases,slo);
    }

    /** 以首次请求时刻为格点原点，重复异值的点始终保留为空。 */
    static List<Point> parse(JsonNode response, long start, long end, int step, boolean ratio) {
        var data = response.path("data");
        var rows = data.path("result");
        verify("success".equals(response.path("status").asText())
                && (!response.has("warnings") || response.path("warnings").isArray() && response.path("warnings").isEmpty())
                && "matrix".equals(data.path("resultType").asText()) && rows.isArray() && rows.size() <= 1);
        long interval = step*1000L;
        Map<Long,Double> values = new HashMap<>();
        if (!rows.isEmpty()) {
            JsonNode samples = rows.get(0).path("values");
            verify(samples.isArray() && samples.size() <= 360);
            for (var sample : samples) {
                verify(sample.isArray() && sample.size() == 2 && sample.get(0).isNumber() && sample.get(1).isTextual());
                try {
                    long time = new BigDecimal(sample.get(0).asText()).movePointRight(3).longValueExact();
                    verify(time >= start && time <= end && (time-start)%interval == 0);
                    String raw = sample.get(1).asText();
                    Double value = Set.of("NaN","+Inf","-Inf").contains(raw) ? null : Double.valueOf(raw);
                    verify(value == null || Double.isFinite(value) && value >= 0 && value<=9007199254740991L && (!ratio || value <= 1));
                    if (values.containsKey(time) && !Objects.equals(values.get(time),value)) value = null;
                    values.put(time,value);
                } catch (NumberFormatException | ArithmeticException badSample) {
                    throw unavailable();
                }
            }
        }
        var points = new ArrayList<Point>();
        for (long t = start; t <= end; t += interval) points.add(new Point(t, values.get(t)));
        return points;
    }
}
