package com.recsys.recengine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.common.recall.RecallChannel;
import com.recsys.common.recall.RecallContext;
import com.recsys.common.recall.RecallExplain;
import com.recsys.common.recall.RecallItem;
import com.recsys.recall.BehaviorSequenceSource;
import com.recsys.recall.MultiChannelRecallService;
import com.recsys.recall.RecallProperties;
import com.recsys.recall.execution.RecallExecution;
import com.recsys.recall.channel.*;
import com.recsys.recall.persistence.mapper.primary.RecallInputMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 04 仅显式执行。用真实导入作业及只读 pgvector 对照独立 Python 全量计算。 */
class RecallCohortIT {
    @org.junit.jupiter.api.io.TempDir Path logs;
    static final String PIN="369f5459eb0bed9c0ed52dde88bdfe8a3cb2c728fd20f8350f212ebb2b4c3f14";
    static final String DATA="30475b0983e793953d9cc179b3d1898509f5d43bea59a42acb01e19963810bf8";
    private final Path module=Path.of("../recsys-offline");
    private final String secret=UUID.randomUUID().toString().replace("-","");

    private final String readerSecret=UUID.randomUUID().toString().replace("-","");

    /** 仅对测试容器建库。子进程无外部数据源配置，应用角色无迁移权限。 */
    private void load(PostgreSQLContainer<?> pg, Path bundle) throws Exception {
        try(var connection=pg.createConnection("");var sql=connection.createStatement()) {
            var db=module.resolve("src/main/resources/db/dataset");
            for(String file:List.of("V001__dataset.sql","V002__vectors.sql","V003__recall.sql")) {
                sql.execute(Files.readString(db.resolve(file)));
            }
            sql.execute("CREATE ROLE loader LOGIN PASSWORD '"+secret+"'");
            sql.execute("CREATE ROLE reader LOGIN PASSWORD '"+readerSecret+"'");
            sql.execute("GRANT USAGE ON SCHEMA training_v1 TO reader,loader");
            sql.execute("GRANT SELECT ON ALL TABLES IN SCHEMA training_v1 TO reader,loader");
            sql.execute("GRANT INSERT ON training_v1.dataset_batch,training_v1.movie,training_v1.rating,"+
                    "training_v1.recall_release,training_v1.recall_tower,training_v1.recall_mind,"+
                    "training_v1.recall_graph_user,training_v1.recall_graph_item,training_v1.recall_code TO loader");
            sql.execute("GRANT UPDATE(committed,state,published_at) ON training_v1.dataset_batch TO loader");
            sql.execute("GRANT UPDATE(published_at) ON training_v1.recall_release TO loader");
        }
        for(var job:List.of("dataset-import","dataset-recall")) {
            var cmd=new ArrayList<>(List.of(Path.of(System.getProperty("java.home"),"bin/java").toString(),
                    "-XX:ActiveProcessorCount=2","-Xmx768m","-jar",System.getenv("BATCH2_OFFLINE_JAR"),
                    "--job="+job,"--dataset-id="+DATA));
            if(job.equals("dataset-import")) {
                cmd.add("--recsys.offline.movielens-path="+System.getenv("BATCH2_DATA"));
                cmd.add("--cutoff-seconds=1537799250");
            } else {
                cmd.addAll(List.of("--scope=local48","--bundle-dir="+bundle,"--bundle-sha256="+PIN));
            }
            var pb=new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(logs.resolve(job+".log").toFile());
            pb.environment().clear();
            pb.environment().putAll(Map.of("DATASET_JDBC_URL",pg.getJdbcUrl(),"DATASET_DB_USER","loader",
                    "DATASET_DB_PASSWORD",secret));
            var child=pb.start();
            try {
                assertTrue(child.waitFor(300,TimeUnit.SECONDS),job);
                assertEquals(0,child.exitValue(),job);
            } finally {
                if(child.isAlive()) child.destroyForcibly().waitFor();
            }
        }
    }

    private final ObjectMapper json = new ObjectMapper();
    private final List<Object> channels = new ArrayList<>();
    private final Map<String, Object> evidence = new LinkedHashMap<>();

    /** 召回器读库中已发布的时点事件，CSV 只用于独立核对。 */
    private void histories(PostgreSQLContainer<?> pg, Map<Long,List<Long>> expected) throws Exception {
        var db = new org.springframework.jdbc.core.JdbcTemplate(new org.springframework.jdbc.datasource
                .DriverManagerDataSource(pg.getJdbcUrl(), "reader", readerSecret));
        var found = new HashMap<Long,List<Long>>();
        db.query("select user_id,item_id from training_v1.published_rating where dataset_id=? "
                + "and rating>=4 and event_seconds<=? order by event_seconds,item_id",
                (org.springframework.jdbc.core.RowCallbackHandler) rs -> {
                    found.computeIfAbsent(rs.getLong(1), k -> new ArrayList<>()).add(rs.getLong(2));
                }, DATA, 1537799250);
        expected.replaceAll((id, items) -> {
            var read = found.getOrDefault(id, List.of());
            assertEquals(items, read);
            return read;
        });
        evidence.put("movies", db.queryForObject("select count(*) from training_v1.published_movie", Integer.class));
        evidence.put("positiveUsers",found.size());
        evidence.put("profiles", db.queryForObject("select count(*) from training_v1.recall_graph_user", Integer.class));
        evidence.put("missing442", db.queryForObject("select count(*) from training_v1.recall_graph_user where user_id=442", Integer.class));
    }

    /** 首次请求和恢复请求使用相同探针；同桶、OOV 和无画像单独核实。 */
    private Map<String,Object> probe(PostgreSQLContainer<?> pg, Path dir, boolean damaged) {
        var inputs = mock(RecallInputMapper.class);
        when(inputs.latestPositiveEvents(eq(1L), anyInt())).thenReturn(List.of(1L));
        var result = new LinkedHashMap<String,Object>();
        LocalIndexesIT.app(dir,true,inputs,pg.getJdbcUrl(),"reader",readerSecret,PIN).run(ctx -> {
            var request = new RecallContext(1,10,"feed").withBehaviorSequence(List.of(1L,155168L));
            var tower = ctx.getBean(TwoTowerRecaller.class);
            var mind = ctx.getBean(MultiInterestRecaller.class);
            var graph = ctx.getBean(GraphRecaller.class);
            var tiger = ctx.getBean(TigerRecaller.class);
            assertEquals(!damaged,tower.isReady());
            assertTrue(mind.isReady() && tiger.isReady());
            var hits = tower.recall(request);
            assertEquals(hits,tower.recall(new RecallContext(5001,10,"feed")));
            assertTrue(mind.recall(request.withBehaviorSequence(List.of(Long.MAX_VALUE))).isEmpty());
            assertTrue(graph.recall(new RecallContext(442,10,"feed")).isEmpty());
            // 两种兴趣在长度边界处形成同一个后缀，较早的第 51 项必须被截去。
            var history=new ArrayList<Long>();
            for(int i=0;i<25;i++) history.addAll(List.of(1L,155168L));
            var tail=mind.recall(request.withBehaviorSequence(List.copyOf(history)));
            history.addFirst(2L);
            assertFalse(tail.isEmpty());
            assertEquals(tail,mind.recall(request.withBehaviorSequence(history)));
            result.put("mindBoundary",tail.getFirst().itemId());
            result.put("tower",hits.stream().limit(2).map(RecallItem::itemId).toList());
            result.put("graph",graph.recall(request).stream().map(RecallItem::itemId).toList());
            result.put("mind",mind.recall(request).stream().map(RecallItem::itemId).toList());
            result.put("tiger",tiger.recall(request).stream().map(RecallItem::itemId).toList());
        });
        return result;
    }

    /** 每个故障只改本次容器或临时目录，核实失败原因，防止把连接故障当作拒载。 */
    private void damage(PostgreSQLContainer<?> pg, Path bundle) throws Exception {
        var copy = Files.createDirectory(logs.resolve("broken"));
        try(var files=Files.list(bundle)) {
            for(var file:files.toList()) Files.copy(file,copy.resolve(file.getFileName()));
        }
        Files.writeString(copy.resolve("user_tower.onnx"),"wrong");
        evidence.put("damaged",probe(pg,copy,true));
        var db = new org.springframework.jdbc.core.JdbcTemplate(new org.springframework.jdbc.datasource
                .DriverManagerDataSource(pg.getJdbcUrl(),pg.getUsername(),pg.getPassword()));
        var rejected = new LinkedHashMap<String,String>();
        for(var kind:List.of("digest","marker","scope","dataset")) {
            var pin = PIN;
            var dir = bundle;
            if(kind.equals("marker")) assertEquals(1,db.update("update training_v1.recall_release set published_at=null"));
            if(kind.equals("digest")) pin="0".repeat(64);
            if(kind.equals("scope") || kind.equals("dataset")) {
                var changed = Files.createDirectory(logs.resolve(kind));
                var content = Files.readString(bundle.resolve("manifest.json"))
                        .replace(kind.equals("scope")?"local48":DATA,kind.equals("scope")?"other":"0".repeat(64));
                Files.writeString(changed.resolve("manifest.json"),content);
                pin = HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(content.getBytes()));
                dir = changed;
            }
            LocalIndexesIT.app(dir,true,mock(RecallInputMapper.class),pg.getJdbcUrl(),"reader",readerSecret,pin).run(ctx->{
                Throwable cause = ctx.getStartupFailure();
                assertNotNull(cause);
                while(cause.getCause()!=null) cause=cause.getCause();
                rejected.put(kind,cause.getMessage());
            });
            if(kind.equals("marker")) assertEquals(1,db.update("update training_v1.recall_release set published_at=now()"));
        }
        evidence.put("rejected",rejected);
        evidence.put("after",probe(pg,bundle,false));
    }

    private void export() throws Exception {
        var output=System.getenv("BATCH2_CHANNELS");
        if(output!=null) {
            evidence.put("channels",channels);
            Files.writeString(Path.of(output),json.writeValueAsString(evidence),java.nio.file.StandardOpenOption.CREATE_NEW);
        }
    }

    @Test void compareEveryUserAndChannel() throws Exception {
        var bundle=Path.of(System.getenv("PROBE_RECALL_DIR"));
        var rows=new ObjectMapper().readTree(Path.of(System.getenv("BATCH2_COHORT")).toFile());
        var histories=new HashMap<Long,List<Long>>();
        int[] groups=new int[5];
        for(var row:rows) {
            var history=new ArrayList<Long>();
            row.required("history").forEach(i->history.add(i.longValue()));
            assertNull(histories.put(row.required("user").longValue(),history));
            groups[row.required("group").intValue()]++;
        }
        assertArrayEquals(new int[]{1,6,20,20,20},groups);
        var inputs=mock(RecallInputMapper.class);
        when(inputs.latestPositiveEvents(anyLong(),anyInt())).thenAnswer(call->histories.get(call.<Long>getArgument(0))
                .reversed().stream().limit(call.<Integer>getArgument(1)).toList());
        var image=DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres");
        try(var pg=new PostgreSQLContainer<>(image)) {
            var run = System.getenv("BATCH2_OWNER");
            if(run!=null) pg.withLabel("recsys.batch2.rank",run);
            pg.start();
            load(pg,bundle);
            histories(pg,histories);
            evidence.put("before",probe(pg,bundle,false));
            var mode = System.getenv("BATCH2_MODE");
            if("cohort".equals(mode)) {
                export();
                return;
            }
            if("bad-bundle".equals(mode)) damage(pg,bundle);
            LocalIndexesIT.app(bundle,true,inputs,pg.getJdbcUrl(),"reader",readerSecret,PIN)
                    .withUserConfiguration(RecentPositiveItemsSource.class, BehaviorSequenceSource.class)
                    .run(ctx->{
                var tower=ctx.getBean(TwoTowerRecaller.class);
                var graph=ctx.getBean(GraphRecaller.class);
                var mind=ctx.getBean(MultiInterestRecaller.class);
                var tiger=ctx.getBean(TigerRecaller.class);
                assertTrue(tower.isReady() && mind.isReady() && tiger.isReady());
                // 首轮先跑服务默认时限，不让宽松对照提前预热线程、索引和模型。
                var defaults = ctx.getBean(RecallProperties.class);
                var timed = new BudgetRun(defaults.getParallel());
                var registry = new SimpleMeterRegistry();
                try {
                    var tasks = new RecallExecution(defaults, registry);
                    try {
                        var service = new MultiChannelRecallService(List.of(tower, mind, graph, tiger), defaults,
                                ctx.getBean(RecentPositiveItemsSource.class), ctx.getBean(BehaviorSequenceSource.class),
                                tasks);
                        timed.measure(service, rows, histories, registry);
                    } finally {
                        tasks.close();
                    }
                } finally {
                    registry.close();
                }
                // 使用另一执行器与配置，避免修改仍在退出的超时任务所见的时限。
                var properties = new RecallProperties();
                var parallel = properties.getParallel();
                parallel.setTimeoutMs(3000);
                parallel.setTotalTimeoutMs(5000);
                parallel.setPrefetchTimeoutMs(1000);
                var meters = new SimpleMeterRegistry();
                try {
                    var execution = new RecallExecution(properties, meters);
                    try {
                        var service = new MultiChannelRecallService(List.of(tower, mind, graph, tiger), properties,
                                ctx.getBean(RecentPositiveItemsSource.class), ctx.getBean(BehaviorSequenceSource.class),
                                execution);
                        verifyCohort(rows, histories, tower, mind, graph, tiger, service, timed);
                        timed.report();
                        evidence.put("budget",timed.outcomes);
                        evidence.put("complete",timed.complete);
                        evidence.put("overBudget",timed.overBudget);
                    } finally {
                        execution.close();
                    }
                } finally {
                    meters.close();
                }
            });
            export();
        }
    }

    /** 先核对参考分，再计算四路各自带来的候选增量。 */
    private void verifyCohort(JsonNode rows, Map<Long, List<Long>> histories, TwoTowerRecaller tower,
                              MultiInterestRecaller mind, GraphRecaller graph, TigerRecaller tiger,
                              MultiChannelRecallService service, BudgetRun timed) {
        var totals = new EnumMap<RecallChannel, Contribution>(RecallChannel.class);
        int merged = 0;
        for (var row : rows) {
            long id = row.required("user").longValue();
            var request = new RecallContext(id,20,"feed").withBehaviorSequence(histories.get(id));
            var raw = Map.of(tower.channel(), tower.recall(request), mind.channel(), mind.recall(request),
                    graph.channel(), graph.recall(request), tiger.channel(), tiger.recall(request));
            check(row,"tower",raw.get(tower.channel()));
            check(row,"mind",raw.get(mind.channel()));
            check(row,"graph",raw.get(graph.channel()));
            check(row,"tiger",raw.get(tiger.channel()));
            var actual = new LinkedHashMap<String,Object>();
            actual.put("user",id);
            for(var entry:Map.of("tower",tower.channel(),"mind",mind.channel(),"graph",graph.channel(),"tiger",tiger.channel()).entrySet()) {
                var items = raw.get(entry.getValue()).stream();
                if(entry.getKey().equals("tiger")) items=items.sorted(Comparator.comparingDouble(RecallItem::recallScore)
                        .reversed().thenComparingLong(RecallItem::itemId));
                actual.put(entry.getKey(),items.limit(row.required(entry.getKey()).size())
                        .map(i->List.of(i.itemId(),i.recallScore())).toList());
            }
            channels.add(actual);
            timed.compare(id, raw);
            merged += compareContributions(service, request, raw, totals);
        }
        assertEquals(4, totals.size());
        assertEquals(merged, totals.values().stream().mapToInt(c -> c.primary).sum());
        int unionSize = merged;
        totals.forEach((channel, stats) -> {
            assertTrue(stats.exclusive > 0, channel.name());
            evidence.put(channel.name(),List.of(stats.users,stats.raw,stats.exclusive,stats.primary,unionSize));
            System.out.printf("recall %s users=%d/%d raw=%d shared=%d exclusive=%d primary=%d merged=%d%n",
                    channel, stats.users, rows.size(), stats.raw, stats.raw - stats.exclusive,
                    stats.exclusive, stats.primary, unionSize);
        });
    }

    /** 请求线程冻结每次融合结果，按完整对照区分合法空集与未返回数据。 */
    private static final class BudgetRun {
        private record Result(RecallExplain explain, List<RecallItem> items) {}
        private final RecallProperties.Parallel budget;
        private final Map<Long, Result> results = new HashMap<>();
        private final List<Long> elapsed = new ArrayList<>();
        private final Map<String, Long> outcomes = new TreeMap<>();
        private final Map<RecallChannel, Integer> empty = new EnumMap<>(RecallChannel.class);
        private final Map<RecallChannel, Integer> drift = new EnumMap<>(RecallChannel.class);
        private int complete, partial, unavailable, overBudget, retained, reference;

        private BudgetRun(RecallProperties.Parallel budget) { this.budget = budget; }

        private void measure(MultiChannelRecallService service, JsonNode rows, Map<Long, List<Long>> histories,
                             SimpleMeterRegistry registry) {
            for (var row : rows) {
                long id = row.required("user").longValue();
                var explain = new RecallExplain();
                var request = new RecallContext(id, 20, "feed", List.of(), Map.of(), explain)
                        .withBehaviorSequence(histories.get(id));
                long start = System.nanoTime();
                var items = service.recall(request);
                long nanos = System.nanoTime() - start;
                elapsed.add(nanos);
                if (nanos > TimeUnit.MILLISECONDS.toNanos(budget.getTotalTimeoutMs())) overBudget++;
                assertNull(results.put(id, new Result(explain, items)));
            }
            // 依据执行器的实际结果码分开统计 timeout、late_result、失败和排队拒绝。
            for (var counter : registry.find("recsys.recall.channel").counters()) {
                var id = counter.getId();
                outcomes.put(id.getTag("channel") + "." + id.getTag("outcome"), (long) counter.count());
            }
            assertEquals(4L * rows.size(), outcomes.values().stream().mapToLong(Long::longValue).sum(),
                    "单请求串行验收不应触发整请求拒绝");
        }

        private void compare(long user, Map<RecallChannel, List<RecallItem>> raw) {
            var result = results.remove(user);
            var explain = result.explain();
            assertEquals(raw.keySet(), explain.perChannel().keySet());
            var union = new HashSet<Long>();
            var merged = new HashSet<Long>();
            for (var item : result.items()) {
                assertTrue(merged.add(item.itemId()));
                assertTrue(raw.keySet().containsAll(item.channels()));
                assertFalse(item.channels().isEmpty());
            }
            boolean full = true;
            for (var channel : raw.keySet()) {
                var expected = new HashSet<Long>();
                raw.get(channel).forEach(item -> expected.add(item.itemId()));
                union.addAll(expected);
                var actual = new HashSet<Long>();
                for (var item : result.items()) if (item.channels().contains(channel)) actual.add(item.itemId());
                assertEquals(actual.size(), explain.perChannel().get(channel));
                if (!explain.onTime(channel)) {
                    assertTrue(actual.isEmpty(), "超时通道不得混入候选");
                    full = false;
                } else if (!actual.equals(expected)) {
                    // 预取失败或内部降级也可能按时返回空集，不能记为真实无历史。
                    drift.merge(channel, 1, Integer::sum);
                    full = false;
                } else if (expected.isEmpty()) {
                    empty.merge(channel, 1, Integer::sum);
                }
            }
            assertFalse(union.isEmpty());
            reference += union.size();
            merged.retainAll(union);
            retained += merged.size();
            if (full) complete++;
            else if (result.items().isEmpty()) unavailable++;
            else partial++;
        }

        private void report() {
            assertTrue(results.isEmpty());
            int n = elapsed.size();
            assertEquals(n, complete + partial + unavailable);
            long first = elapsed.getFirst();
            elapsed.sort(Long::compareTo);
            System.out.printf(Locale.ROOT, "budget channelMs=%d totalMs=%d prefetchMs=%d n=%d firstMs=%.3f "
                            + "p95Ms=%.3f p99Ms=%.3f overBudget=%d complete=%d partial=%d unavailable=%d "
                            + "retained=%d/%d legalEmpty=%s drift=%s outcomes=%s%n",
                    budget.getTimeoutMs(), budget.getTotalTimeoutMs(), budget.getPrefetchTimeoutMs(), n,
                    first / 1e6, elapsed.get((int)Math.ceil(n * .95) - 1) / 1e6,
                    elapsed.get((int)Math.ceil(n * .99) - 1) / 1e6, overBudget, complete, partial, unavailable,
                    retained, reference, empty, drift, outcomes);
            // 默认只验证统计与集合一致性，显式要求全量时拒绝降级和超时。
            assertTrue(complete > 0, "未完成任何一次四路对照");
            if (Boolean.getBoolean("probe.requireFull")) {
                assertEquals(n, complete);
                assertEquals(0, overBudget);
            }
        }
    }

    /** 按用户计数，同件物品在不同用户处分别贡献一次。主来源不等于独有来源。 */
    private static final class Contribution {
        int users, raw, exclusive, primary;
    }

    /** 保持历史和配额不变，实跑四路及四组逐路关闭的对照，逐物品验证来源归属。 */
    private int compareContributions(MultiChannelRecallService service, RecallContext request,
                                     Map<RecallChannel, List<RecallItem>> raw,
                                     Map<RecallChannel, Contribution> totals) {
        var enabled = EnumSet.copyOf(raw.keySet());
        var all = mergedCandidates(service, request, raw, enabled);
        for (var channel : raw.keySet()) {
            var others = EnumSet.copyOf(enabled);
            others.remove(channel);
            var remaining = mergedCandidates(service, request, raw, others);
            var stats = totals.computeIfAbsent(channel, ignored -> new Contribution());
            if (!raw.get(channel).isEmpty()) stats.users++;
            stats.raw += raw.get(channel).size();
            stats.exclusive += all.size() - remaining.size();
            stats.primary += (int) all.stream().filter(i -> i.channel() == channel).count();
        }
        return all.size();
    }

    /** 独立汇总单路结果，超时或异常不可冒充冷用户的合法空集。 */
    private List<RecallItem> mergedCandidates(MultiChannelRecallService service, RecallContext request,
                                              Map<RecallChannel, List<RecallItem>> raw,
                                              Set<RecallChannel> enabled) {
        var explain = new RecallExplain();
        var merged = service.recall(new RecallContext(request.userId(), request.size(), request.scene(),
                List.copyOf(enabled), request.params(), explain).withBehaviorSequence(request.behaviorSequence()));
        assertEquals(enabled, explain.perChannel().keySet());
        var sources = new HashMap<Long, Set<RecallChannel>>();
        for (var channel : enabled) {
            assertTrue(explain.onTime(channel), channel.name());
            assertEquals(raw.get(channel).size(), explain.perChannel().get(channel), channel.name());
            for (var item : raw.get(channel)) {
                sources.computeIfAbsent(item.itemId(), ignored -> EnumSet.noneOf(RecallChannel.class)).add(channel);
            }
        }
        assertEquals(sources.size(), merged.size());
        for (var item : merged) {
            assertEquals(sources.remove(item.itemId()), Set.copyOf(item.channels()));
            assertEquals(item.channels().size(), Set.copyOf(item.channels()).size());
            assertEquals(item.channel(), item.channels().getFirst());
            assertTrue(Double.isFinite(item.recallScore()));
        }
        assertTrue(sources.isEmpty());
        return merged;
    }

    /** 向量按精确顺序比较。TIGER 同码整组比较，避免把并列的内部迭代顺序当成模型误差。 */
    private void check(JsonNode row,String channel,List<RecallItem> actual) {
        var expected=row.required(channel);
        var label=channel+" group="+row.get("group");
        var got=actual.stream().map(RecallItem::itemId).distinct().count();
        assertEquals(actual.size(),got,label);
        var ranked=channel.equals("tiger")?actual.stream().sorted(Comparator.comparingDouble(RecallItem::recallScore)
                .reversed().thenComparingLong(RecallItem::itemId)).toList():actual;
        int n=expected.size();
        if(channel.equals("tiger") || n==0) assertEquals(n,ranked.size(),label);
        assertTrue(ranked.size()>=n,label);
        for(int i=0;i<n;i++) {
            var pair=expected.get(i);
            assertEquals(pair.get(0).longValue(),ranked.get(i).itemId(),label+" rank="+(i+1));
            assertEquals(pair.get(1).doubleValue(),ranked.get(i).recallScore(),1e-5,label);
        }
    }
}
