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
            pg.start();
            load(pg,bundle);
            LocalIndexesIT.app(bundle,true,inputs,pg.getJdbcUrl(),"reader",readerSecret,PIN)
                    .withUserConfiguration(RecentPositiveItemsSource.class, BehaviorSequenceSource.class)
                    .run(ctx->{
                var tower=ctx.getBean(TwoTowerRecaller.class);
                var graph=ctx.getBean(GraphRecaller.class);
                var mind=ctx.getBean(MultiInterestRecaller.class);
                var tiger=ctx.getBean(TigerRecaller.class);
                assertTrue(tower.isReady() && mind.isReady() && tiger.isReady());
                // 专项验证候选集合，不借本机宽松预算推断在线时延达标。
                var properties = ctx.getBean(RecallProperties.class);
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
                        verifyCohort(rows, histories, tower, mind, graph, tiger, service);
                    } finally {
                        execution.close();
                    }
                } finally {
                    meters.close();
                }
            });
        }
    }

    /** 先核对参考分，再计算四路各自带来的候选增量。 */
    private void verifyCohort(JsonNode rows, Map<Long, List<Long>> histories, TwoTowerRecaller tower,
                              MultiInterestRecaller mind, GraphRecaller graph, TigerRecaller tiger,
                              MultiChannelRecallService service) {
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
            merged += compareContributions(service, request, raw, totals);
        }
        assertEquals(4, totals.size());
        assertEquals(merged, totals.values().stream().mapToInt(c -> c.primary).sum());
        int unionSize = merged;
        totals.forEach((channel, stats) -> {
            assertTrue(stats.exclusive > 0, channel.name());
            System.out.printf("recall %s users=%d/%d raw=%d shared=%d exclusive=%d primary=%d merged=%d%n",
                    channel, stats.users, rows.size(), stats.raw, stats.raw - stats.exclusive,
                    stats.exclusive, stats.primary, unionSize);
        });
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
