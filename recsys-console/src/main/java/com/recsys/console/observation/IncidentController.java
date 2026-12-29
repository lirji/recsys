package com.recsys.console.observation;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.recsys.common.error.ErrorCode;
import com.recsys.console.persistence.mapper.primary.ObservationMapper;
import com.recsys.console.persistence.mapper.primary.ObservationMapper.*;
import com.recsys.platform.security.ResourceAccess;
import com.recsys.platform.web.PublicHttpException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.util.*;
import static com.recsys.console.observation.ObservationGuard.*;

/** 事件读取、按版本处置与原号回查。检查键为不可变的值班授权边界。 */
@RestController
@ConditionalOnProperty(name="recsys.console.observation.incidents", havingValue="true")
@PreAuthorize("hasRole('ADMIN')")
@RequestMapping(value="/api/console/incidents",produces="application/json")
public class IncidentController {
    private final ObservationMapper mapper;
    private final ObservationSettings settings;
    private final ResourceAccess access;
    private final IncidentPages pages;
    private final TransactionTemplate tx;
    private final ObjectMapper strict;

    public IncidentController(ObservationMapper mapper, ObservationSettings settings, ResourceAccess access,
                              IncidentPages pages, ObjectMapper json, PlatformTransactionManager manager) {
        this.mapper = mapper;
        this.settings = settings;
        this.access = access;
        this.pages = pages;
        tx = new TransactionTemplate(manager);
        tx.setTimeout(4);
        strict = json.copy().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    record Item(String incidentId,String source,String severity,String state,long openedAt,long lastSeenAt,
                String assigneeLabel,String version) {}
    record Page(List<Item> items,String nextCursor) {}
    record Candidate(String id,String label) {}
    record Detail(@JsonUnwrapped Item item,String summary,boolean canReadLogs,List<Candidate> assignees,
                  List<String> allowedActions,List<Entry> timeline) {}
    record Log(long atMs,String service,String level,String summary,String traceId) {}
    record Logs(String incidentId,List<Log> items,boolean truncated) {}
    record Receipt(String incidentId,UUID commandId,String state,String version) {}

    private void audit(String operation,String resource,UUID command) {
        verify(mapper.audit(access.scope(),access.actor(),operation,resource,command,null,null,"ALLOW")==1);
    }

    private static String label(String text,int limit) {
        verify(text!=null && !text.isBlank() && text.length()<=limit && !text.matches("(?s).*[\\p{Cc}\\p{Cf}].*"));
        return text;
    }

    private static Item item(Row row) {
        verify(ID.matcher(row.incidentId()).matches() && ID.matcher(row.version()).matches());
        if (row.assigneeLabel()!=null) label(row.assigneeLabel(),120);
        return new Item(row.incidentId(),row.source(),row.severity(),row.state(),row.openedAt(),
                row.lastSeenAt(),row.assigneeLabel(),row.version());
    }

    private Row load(String id) {
        input(ID.matcher(id).matches());
        access.actor();
        Row row = mapper.incident(access.scope(),id);
        visible(row!=null && settings.checks().contains(row.checkKey())
                && access.allows("incident",row.checkKey(),"view"));
        return row;
    }

    /** 固定时间窗与筛选组合，按当前授权重新打开游标。 */
    @GetMapping
    public Page search(@RequestParam MultiValueMap<String,String> params,
                       @RequestParam(required=false) String source, @RequestParam(required=false) String state,
                       @RequestParam(required=false) Long fromMs, @RequestParam(required=false) Long toMs,
                       @RequestParam(required=false) String cursor, @RequestParam int limit) {
        parameters(params,"source","state","fromMs","toMs","cursor","limit");
        input(limit==IncidentPages.LIMIT && (fromMs==null)==(toMs==null));
        if (fromMs!=null) window(fromMs,toMs);
        input(source==null || Set.of("service","latency","data-quality").contains(source));
        input(state==null || Set.of("OPEN","ACKNOWLEDGED","RESOLVED").contains(state));
        var actor = access.actor();
        verify(!settings.checks().isEmpty());
        var keys = settings.checks().stream().filter(k -> access.allows("incident",k,"view")).sorted().toList();
        if (keys.isEmpty()) throw new PublicHttpException(ErrorCode.FORBIDDEN);
        var query = new IncidentPages.Query(access.scope(),actor,keys,source,state,fromMs,toMs);
        var page = cursor==null ? pages.create(query,mapper.search(query.scope(),keys,source,state,fromMs,toMs))
                : pages.open(query,cursor);
        var items = new ArrayList<Item>();
        for (var ref : page.entries()) {
            var row = mapper.incident(query.scope(),ref.id());
            if (row==null || !keys.contains(row.checkKey()) || !row.version().equals(ref.version())) {
                throw new PublicHttpException(ErrorCode.CONFLICT);
            }
            items.add(item(row));
        }
        audit("search","incidents",null);
        return new Page(items,page.nextCursor());
    }

    private boolean canReadLogs(Row row) {
        return settings.logs() && !settings.summaries().isEmpty()
                && access.allows("incident",row.checkKey(),"logs")
                && mapper.ready(access.scope(),"logs",row.checkKey());
    }

    private List<Duty> roster(Row row) {
        var people = mapper.duty(access.scope(),row.checkKey());
        verify(people.size()<=100);
        for (Duty d : people) {
            verify(ID.matcher(d.memberId()).matches());
            label(d.label(),120);
        }
        return people;
    }

    /** 只返回批准的显示名，候选人使用对外编号，状态变更期间的混合读取拒绝返回。 */
    @GetMapping("/{id}")
    public Detail read(@PathVariable String id, @RequestParam MultiValueMap<String,String> params) {
        parameters(params);
        var row = load(id);
        var actions = new ArrayList<String>();
        var candidates = new ArrayList<Candidate>();
        if (settings.actions() && !row.state().equals("RESOLVED")) {
            var people = roster(row);
            if (people.stream().anyMatch(d -> d.actor().equals(access.actor()))) {
                if (row.state().equals("OPEN") && access.allows("incident",row.checkKey(),"claim")) {
                    actions.add("CLAIM");
                }
                if (access.allows("incident",row.checkKey(),"transfer")) {
                    for (Duty d : people) {
                        if (!d.actor().equals(row.assignee())) candidates.add(new Candidate(d.memberId(),d.label()));
                    }
                    if (!candidates.isEmpty()) actions.add("TRANSFER");
                }
                if (access.allows("incident",row.checkKey(),"resolve")) actions.add("RESOLVE");
            }
        }
        List<Entry> timeline = mapper.timeline(access.scope(),id);
        timeline.forEach(e -> label(e.actorLabel(),120));
        if (!row.version().equals(load(id).version())) throw new PublicHttpException(ErrorCode.CONFLICT);
        boolean logs = canReadLogs(row);
        audit("detail",id,null);
        return new Detail(item(row),"诊断异常 " + row.checkKey(),logs,candidates,actions,timeline);
    }

    /** 受控分类映射代替原始行。事件授权与日志权限独立核对。 */
    @GetMapping("/{id}/logs")
    public Logs logs(@PathVariable String id, @RequestParam long fromMs, @RequestParam long toMs,
                     @RequestParam(required=false) String traceId, @RequestParam MultiValueMap<String,String> params) {
        parameters(params,"fromMs","toMs","traceId");
        window(fromMs,toMs);
        var row = load(id);
        if (!canReadLogs(row)) throw new PublicHttpException(ErrorCode.FORBIDDEN);
        String trace = traceId==null ? null : traceId(traceId);
        if (trace!=null) access.require("incident",row.checkKey(),"log_trace");
        long start = Math.max(fromMs,row.openedAt());
        long end = Math.min(toMs,row.lastSeenAt());
        List<EventLog> rows = start>end ? List.of() : mapper.logs(access.scope(),id,start,end,trace);
        boolean showTrace = trace!=null || access.allows("incident",row.checkKey(),"log_trace");
        var result = new ArrayList<Log>();
        for (EventLog log : rows) {
            if (result.size()==100) break;
            verify(ID.matcher(log.service()).matches());
            var summary = label(settings.summaries().get(log.summaryCode()),600);
            String value = showTrace && log.traceId()!=null ? traceId(log.traceId()) : null;
            result.add(new Log(log.atMs(),log.service(),log.level(),summary,value));
        }
        audit("logs",id,null);
        return new Logs(id,result,rows.size()>100);
    }

    private static UUID uuid(String value) {
        UUID id = UUID.fromString(value);
        input(id.toString().equalsIgnoreCase(value));
        return id;
    }

    private static Receipt receipt(Command command,String id,String actor) {
        visible(command!=null && command.incidentId().equals(id) && command.actor().equals(actor));
        return new Receipt(id,command.commandId(),command.state(),command.version());
    }

    /** 原号只读主库，停写后仍可查询。 */
    @GetMapping("/{id}/actions/{commandId}")
    public Receipt lookup(@PathVariable String id,@PathVariable String commandId,
                          @RequestParam MultiValueMap<String,String> params) {
        parameters(params);
        load(id);
        UUID command = uuid(commandId);
        Receipt answer = receipt(mapper.command(access.scope(),command),id,access.actor());
        audit("command",id,command);
        return answer;
    }

    private static String field(JsonNode body,String name) {
        var node = body.path(name);
        input(node.isTextual() && ID.matcher(node.textValue()).matches());
        return node.textValue();
    }

    /** 命令内容严格封闭。授权发生在事务外，锁内复核处理人和目标。 */
    @PostMapping(value="/{id}/actions",consumes="application/json")
    public Receipt submit(@PathVariable String id,HttpServletRequest request) {
        input(request.getQueryString()==null);
        if (!settings.actions()) throw new PublicHttpException(ErrorCode.FORBIDDEN);
        JsonNode body;
        try {
            byte[] data = request.getInputStream().readNBytes(4097);
            input(data.length<=4096);
            body = strict.readTree(data);
        } catch (IOException e) {
            throw new PublicHttpException(ErrorCode.BAD_REQUEST);
        }
        input(body!=null && body.isObject());
        String action = field(body,"action");
        input(Set.of("CLAIM","TRANSFER","RESOLVE").contains(action));
        boolean transfer = action.equals("TRANSFER");
        input(body.size()==(transfer ? 4 : 3));
        var wanted = new Command(uuid(field(body,"commandId")),id,access.actor(),action,field(body,"expectedVersion"),
                transfer ? field(body,"assigneeId") : null,"PENDING",null);
        Row row = load(id);
        access.require("incident",row.checkKey(),action.toLowerCase(Locale.ROOT));
        String scope = access.scope();
        var result = tx.execute(s -> apply(scope,row,wanted));
        // 先提交可回查的拒绝事实，再向提交方返回冲突。
        verify(result!=null);
        if (result.state().equals("REJECTED")) throw new PublicHttpException(ErrorCode.CONFLICT);
        return result;
    }

    private Receipt apply(String scope,Row original,Command cmd) {
        if (mapper.reserve(scope,cmd)==0) {
            Command prior = mapper.command(scope,cmd.commandId());
            var saved = receipt(prior,cmd.incidentId(),cmd.actor());
            if (!prior.action().equals(cmd.action()) || !prior.expectedVersion().equals(cmd.expectedVersion())
                    || !Objects.equals(prior.assigneeId(),cmd.assigneeId())) {
                throw new PublicHttpException(ErrorCode.CONFLICT);
            }
            return saved;
        }
        mapper.lockCursor(scope,original.checkKey());
        var row = mapper.incident(scope,cmd.incidentId());
        verify(row!=null && row.checkKey().equals(original.checkKey()));
        var people = roster(row);
        Duty me = people.stream().filter(d -> d.actor().equals(cmd.actor())).findFirst()
                .orElseThrow(() -> new PublicHttpException(ErrorCode.FORBIDDEN));
        boolean transfer = cmd.action().equals("TRANSFER");
        boolean resolve = cmd.action().equals("RESOLVE");
        Duty target = transfer ? people.stream().filter(d -> d.memberId().equals(cmd.assigneeId()))
                .findFirst().orElse(null) : me;
        boolean accepted = row.version().equals(cmd.expectedVersion()) && !row.state().equals("RESOLVED")
                && (resolve || (transfer ? target!=null && !target.actor().equals(row.assignee())
                : row.state().equals("OPEN")));
        String version = row.version();
        if (accepted) {
            version = UUID.randomUUID().toString();
            long time = Math.max(System.currentTimeMillis(),row.lastSeenAt());
            verify(mapper.mutate(scope,row.incidentId(),row.version(),version,
                    resolve ? "RESOLVED" : "ACKNOWLEDGED",resolve ? null : target.actor(),
                    resolve ? null : target.label())==1);
            if (resolve) verify(mapper.advance(scope,row.checkKey(),time/60000)==1);
            verify(mapper.append(scope,row.incidentId(),time,cmd.action(),me.label(),cmd.commandId())==1);
        }
        String state = accepted ? "COMPLETED" : "REJECTED";
        verify(mapper.finish(scope,cmd.commandId(),state,version)==1);
        verify(mapper.audit(scope,cmd.actor(),cmd.action(),row.incidentId(),cmd.commandId(),
                row.version(),version,state)==1);
        return new Receipt(row.incidentId(),cmd.commandId(),state,version);
    }
}
