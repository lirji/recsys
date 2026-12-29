package com.recsys.console.observation;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.console.persistence.mapper.primary.ObservationMapper;
import com.recsys.platform.security.ResourceAccess;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.*;

import java.util.*;
import static com.recsys.console.observation.ObservationGuard.*;

/** 先授权完整采集清单，再取 Tempo 原始数据。对外只输出受管模板和时间线。 */
@RestController
@ConditionalOnProperty(name="recsys.console.observation.traces", havingValue="true")
@PreAuthorize("hasRole('ADMIN')")
public class TraceController {
    private final ObservationMapper mapper;
    private final ResourceAccess access;
    private final ObjectMapper json;
    private final BoundedSource source;

    public TraceController(ObservationSettings settings, ObservationMapper mapper, ResourceAccess access,
                           ObjectMapper json) {
        this.mapper = mapper;
        this.access = access;
        this.json = json;
        this.source = new BoundedSource(settings.tempoUrl(), json);
    }

    record Span(String spanId, String parentId, String service, String operation, long startOffsetUs,
                long durationUs, String status) {}
    record Trace(String traceId, long rootStartMs, long durationUs, boolean truncated, List<Span> spans) {}

    /** 授权索引缺失、到期或跨范围，均隐藏该追踪的存在性。 */
    @GetMapping(value="/api/console/traces/{traceId}",produces="application/json")
    public Trace read(@PathVariable String traceId, @RequestParam MultiValueMap<String,String> params) {
        parameters(params);
        String id = traceId(traceId);
        access.require("observation", "traces", "view");
        var index = mapper.trace(access.scope(), id);
        visible(index != null);
        JsonNode manifest;
        try {
            manifest = json.readTree(index.manifest());
        } catch (JsonProcessingException e) {
            throw unavailable();
        }
        verify(manifest.isObject() && manifest.has(index.rootId()));
        Set<String> resources = new HashSet<>();
        for (var item : manifest) {
            String resource = item.path("resource").asText("");
            String service = item.path("service").asText("");
            verify(ID.matcher(resource).matches() && ID.matcher(service).matches());
            resources.add(service + "/" + resource);
        }
        verify(resources.size() <= 32);
        for (String resource : resources) visible(access.allows("trace_resource", resource, "view"));
        long start = index.startNs() / 1_000_000_000L;
        long end = index.endNs() / 1_000_000_000L + 1;
        verify(end - start <= 86400);
        JsonNode body = source.fetch("/api/traces/" + id + "?start=" + start + "&end=" + end, true);
        Trace trace = project(id, index, manifest, body);
        verify(mapper.audit(access.scope(), access.actor(), "trace", id, null, null, null, "ALLOW") == 1);
        return trace;
    }

    /** 兼容 Tempo OTLP 输出的十六进制或标准 Base64 标识，不接收全零标识。 */
    private static String hex(JsonNode value, int bytes) {
        String raw = value.asText("");
        if (!raw.matches("[0-9a-fA-F]{" + bytes*2 + "}")) {
            try {
                raw = HexFormat.of().formatHex(Base64.getDecoder().decode(raw));
            } catch (IllegalArgumentException e) {
                throw unavailable();
            }
        }
        verify(raw.length() == bytes*2 && !raw.equals("0".repeat(bytes*2)));
        return raw.toLowerCase(Locale.ROOT);
    }

    private static long nanos(JsonNode value) {
        try {
            return Long.parseLong(value.asText());
        } catch (NumberFormatException e) {
            throw unavailable();
        }
    }

    private static String status(JsonNode code) {
        return switch (code.asText("0")) {
            case "0","STATUS_CODE_UNSET" -> "UNSET";
            case "1","STATUS_CODE_OK" -> "OK";
            case "2","STATUS_CODE_ERROR" -> "ERROR";
            default -> throw unavailable();
        };
    }

    private static Trace project(String id, ObservationMapper.TraceIndex index, JsonNode manifest, JsonNode body) {
        var batches = body.path("batches");
        if (batches.isMissingNode()) batches = body.path("resourceSpans");
        verify(batches.isArray());
        var seen = new HashSet<String>();
        var spans = new ArrayList<Span>();
        long rootStart = nanos(manifest.path(index.rootId()).path("startNs"));
        long rootDuration = -1;
        for (var batch : batches) {
            String service = null;
            for (var attr : batch.path("resource").path("attributes")) {
                if ("service.name".equals(attr.path("key").asText())) {
                    verify(service == null);
                    service = attr.path("value").path("stringValue").asText("");
                }
            }
            verify(service != null && ID.matcher(service).matches());
            var scopes = batch.path("scopeSpans");
            if (scopes.isMissingNode()) scopes = batch.path("instrumentationLibrarySpans");
            verify(scopes.isArray());
            for (var scope : scopes) {
                verify(scope.path("spans").isArray());
                for (var raw : scope.path("spans")) {
                    visible(hex(raw.path("traceId"), 16).equals(id));
                    String span = hex(raw.path("spanId"), 8);
                    JsonNode trusted = manifest.get(span);
                    visible(trusted != null && service.equals(trusted.path("service").asText()));
                    verify(seen.add(span));
                    String template = trusted.path("operation").asText("");
                    verify(template.length() <= 160 && template.matches(
                            "(?:(?:GET|POST|PUT|DELETE|PATCH|HEAD|OPTIONS) )?[A-Za-z0-9_./:{}-]+"));
                    long from = nanos(raw.path("startTimeUnixNano")), to = nanos(raw.path("endTimeUnixNano"));
                    verify(from >= index.startNs() && to <= index.endNs() && to >= from
                            && from == nanos(trusted.path("startNs")));
                    String parent = raw.path("parentSpanId").asText("").isEmpty()
                            ? null : hex(raw.path("parentSpanId"), 8);
                    if (span.equals(index.rootId())) {
                        verify(parent == null);
                        rootDuration = (to-from)/1000;
                    }
                    spans.add(new Span(span, parent, service, template, (from-rootStart)/1000, (to-from)/1000,
                            status(raw.path("status").path("code"))));
                }
            }
        }
        verify(rootDuration >= 0 && seen.size() == manifest.size());
        spans.sort(Comparator.comparingLong(Span::startOffsetUs).thenComparing(Span::spanId));
        if (spans.size() > 300) {
            // 截断时优先保证根存在，然后按时间保留最早调用及其祖先。
            Map<String,Span> byId = new HashMap<>();
            spans.forEach(s -> byId.put(s.spanId(), s));
            Set<String> keep = new HashSet<>(Set.of(index.rootId()));
            for (var s : spans) {
                if (keep.size() == 300) break;
                var branch = new LinkedHashSet<String>();
                while (s != null && !keep.contains(s.spanId()) && branch.add(s.spanId())) {
                    s = byId.get(s.parentId());
                }
                for (String ancestor : branch.reversed()) {
                    if (keep.size() == 300) break;
                    keep.add(ancestor);
                }
            }
            spans.removeIf(s -> !keep.contains(s.spanId()));
        }
        return new Trace(id, rootStart/1_000_000, rootDuration, seen.size() > 300, spans);
    }
}
