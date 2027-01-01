import com.recsys.ad.persistence.mapper.sharded.AdCatalogMapper;
import com.recsys.common.content.ItemCatalogReader.ScoredId;
import com.recsys.content.persistence.mapper.ItemCatalogMapper;
import com.recsys.offline.persistence.mapper.primary.AbReportMapper;
import com.recsys.offline.persistence.model.BehaviorSource;
import com.recsys.persistence.spring.SpringSqlSessions;
import com.recsys.recall.persistence.mapper.primary.RecallInputMapper;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static com.recsys.content.persistence.model.CatalogTable.OWNED;

/** 只在独占 PG 的网络命名空间运行，读取项目实际 Mapper 和 XML。 */
public final class MapperProbe {
    private final DriverManagerDataSource db = new DriverManagerDataSource(
            "jdbc:postgresql://127.0.0.1:5432/parallel_fixture?options=-c%20default_transaction_read_only=on",
            "postgres", System.getenv("POSTGRES_PASSWORD"));

    private <T> T mapper(Class<T> type, String dir) throws Exception {
        // 内容目录复用了 ItemMapper.tableName，需要与同目录的 XML 一起加载。
        String xml = type == ItemCatalogMapper.class ? "*" : type.getSimpleName();
        var pattern = "classpath*:mapper/" + dir + "/" + xml + ".xml";
        return SpringSqlSessions.postgres(SpringSqlSessions.create(db, pattern)).getMapper(type);
    }

    private static void check(String label, Object actual, Object expected) {
        if (!Objects.equals(actual, expected)) {
            throw new AssertionError(label + " 预期 " + expected + "，实际 " + actual);
        }
    }

    private void catalog() throws Exception {
        var items = mapper(ItemCatalogMapper.class, "content/primary");
        check("英文全文检索", items.lexicalSearch(OWNED, "Dawn Letter", 10).getFirst().itemId(), 73000001L);
        check("热门首位", items.hotByPopularity(OWNED, 3).getFirst().itemId(), 73000001L);
        check("类目数", items.distinctCategories(OWNED).size(), 16);
        var cases = Map.<String, List<Long>>of(
                "晨曦来信", List.of(73000001L), "晨曦來信", List.of(73000001L),
                "晨熙来信", List.of(73000513L), "chenxilaixin", List.of(73000001L, 73000513L),
                "别馆", List.of(73000004L, 73000005L), "旧站", List.of(),
                "外部词", List.of(), "退役词", List.of(), "不存在的标题", List.of());
        cases.forEach((key, expected) -> check(key, items.aliases(OWNED, "synthetic_parallel_v1", "g1", key, 10)
                .stream().map(ScoredId::itemId).toList(), expected));
    }

    private void recall() throws Exception {
        var inputs = mapper(RecallInputMapper.class, "recall/primary");
        check("无历史无兴趣", inputs.categories(72000001L), List.of());
        check("兴趣冷启动", inputs.categories(72000065L), List.of("Adventure", "Documentary"));
        check("先筛正反馈再排时间", inputs.recentInterestItems(72001017L, 2), List.of(73000010L, 73000020L));
        check("旧查询按编号降序", inputs.recentPositiveItems(72001017L, 2), List.of(73000999L, 73000900L));
        check("同时间评分阈值", inputs.recentInterestItems(72001018L, 10),
                List.of(73000006L, 73000005L, 73000004L));
    }

    private void reports() throws Exception {
        var report = mapper(AbReportMapper.class, "offline/primary");
        var clicks = Map.of("recall:base;rank:v1;rerank:mmr", 400L, "recall:base;rank:onnx;rerank:mmr", 600L,
                "recall:plus;rank:v1;rerank:mmr", 800L, "recall:plus;rank:onnx;rerank:mmr", 1000L);
        var buckets = new HashSet<String>();
        report.scanBuckets(BehaviorSource.USER_BEHAVIOR, "2026-12-25", "2027-01-01", "parallel-feed", ctx -> {
            var b = ctx.getResultObject();
            check("曝光", b.impressions(), 4000L);
            check("用户", b.users(), 200L);
            check("点击", b.clicks(), clicks.get(b.bucket()));
            buckets.add(b.bucket());
        });
        check("四桶", buckets, clicks.keySet());
    }

    private void ads() throws Exception {
        var ads = mapper(AdCatalogMapper.class, "ad/sharded");
        var ids = new HashSet<Long>();
        ads.activeDetails(null, ctx -> ids.add(ctx.getResultObject().adId()));
        // 目录过滤暂停、待审和驳回。预算超限在另一层判断。
        var expected = new HashSet<Long>();
        for (int owner = 1; owner <= 64; owner++) {
            if (owner % 8 == 0) continue;
            for (int n = 1; n <= 9; n++) expected.add(75000000L + (owner - 1) * 12 + n);
        }
        check("广告目录", ids, expected);
        var creatives = new ArrayList<Long>();
        ads.activeCreatives(List.of(75000001L), ctx -> creatives.add(ctx.getResultObject().creativeId()));
        check("仅展示审核通过且启用的创意", creatives, List.of(10L));
    }

    /** 在同一数据库快照中比对四条业务读取路径。 */
    public static void main(String[] args) throws Exception {
        var probe = new MapperProbe();
        probe.catalog();
        probe.recall();
        probe.reports();
        probe.ads();
        System.out.println("MAPPER_VERIFY  目录检索、召回输入、四桶报表和广告目录通过");
    }
}
