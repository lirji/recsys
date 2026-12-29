package com.recsys.content;

import com.recsys.common.content.ItemCatalogReader;
import com.recsys.common.query.TermWeight;
import com.recsys.content.persistence.mapper.ItemCatalogMapper;
import com.recsys.content.persistence.model.CatalogTable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * 目录读取只保留查询权重选择；数据库语义集中在 Mapper XML。
 * 两种来源复用查询契约，异常继续交给调用方按既有规则降级。
 */
public abstract class AbstractItemCatalogReader implements ItemCatalogReader {

    protected final ItemCatalogMapper mapper;
    private String[] aliasVersion;

    /** 固定词典代不接受请求覆盖。未启用时不增加查询或改变英文排序。 */
    @org.springframework.beans.factory.annotation.Autowired
    void bindAliases(@org.springframework.beans.factory.annotation.Value("${recsys.search.alias-version:}") String version) {
        if (version.isEmpty()) return;
        if (!version.matches("[A-Za-z0-9_-]{1,48}:[A-Za-z0-9_-]{1,64}")) {
            throw new IllegalArgumentException("检索词典版本格式无效");
        }
        aliasVersion = version.split(":");
    }

    protected AbstractItemCatalogReader(ItemCatalogMapper mapper) {
        this.mapper = mapper;
    }

    /** 来源由部署配置选择，不能接受请求传入的表名。 */
    protected abstract CatalogTable itemTable();

    @Override
    public List<ScoredId> lexicalSearch(String query, List<TermWeight> terms, int limit) {
        List<TermWeight> boosted = terms == null ? List.of() : terms.stream()
                .filter(t -> t != null && t.term() != null && !t.term().isBlank())
                .filter(t -> Double.isFinite(t.weight()) && t.weight() > 1.0)
                .toList();
        if (boosted.isEmpty()) return lexicalSearch(query, limit);
        // IDF=1 表示中性权重；仅增量权重参与候选加分，保持旧评分尺度。
        List<String> termArray = boosted.stream().map(TermWeight::term).toList();
        Double[] boostArray = boosted.stream().map(t -> t.weight() - 1.0).toArray(Double[]::new);
        return mergeAliases(query, limit, mapper.weightedLexicalSearch(itemTable(), query, termArray, boostArray, limit));
    }

    @Override
    public List<ScoredId> lexicalSearch(String query, int limit) {
        return mergeAliases(query, limit, mapper.lexicalSearch(itemTable(), query, limit));
    }

    /** 同一物品保留较高相关分，词典故障只退回原有全文结果。 */
    private List<ScoredId> mergeAliases(String query, int limit, List<ScoredId> original) {
        if (aliasVersion == null || limit < 1) return original;
        String norm = TitleAliasIndexer.normalize(query);
        if (norm.isEmpty()) return original;
        List<ScoredId> aliases;
        try {
            aliases = mapper.aliases(itemTable(), aliasVersion[0], aliasVersion[1], norm, Math.min(limit, 1000));
        } catch (org.springframework.dao.DataAccessException unavailable) {
            org.slf4j.LoggerFactory.getLogger(getClass()).debug("别名词典不可用，保留原有全文结果");
            return original;
        }
        if (aliases.isEmpty()) return original;
        var merged = new java.util.HashMap<Long, ScoredId>();
        original.forEach(row -> merged.put(row.itemId(), row));
        aliases.forEach(row -> merged.merge(row.itemId(), row, (a, b) -> a.score() >= b.score() ? a : b));
        return merged.values().stream().sorted(java.util.Comparator.comparingDouble(ScoredId::score)
                .reversed().thenComparingLong(ScoredId::itemId)).limit(limit).toList();
    }

    @Override
    public List<CatItem> byCategories(Collection<String> categories, int limit) {
        return mapper.byCategories(itemTable(), new ArrayList<>(categories), limit);
    }

    @Override
    public List<ColdItem> coldStartByCategory(int perCategory, int limit) {
        return mapper.coldStartByCategory(itemTable(), perCategory, limit);
    }

    @Override
    public List<ScoredId> hotByPopularity(int limit) {
        return mapper.hotByPopularity(itemTable(), limit);
    }

    @Override
    public List<String> recentTitles(long userId, int limit) {
        return mapper.recentTitles(itemTable(), userId, limit);
    }

    @Override
    public List<CatId> recentRatedCategories(long userId, int limit) {
        return mapper.recentRatedCategories(itemTable(), userId, limit);
    }

    @Override
    public List<CatCount> categoryCountsByTitleLike(List<String> ilikePatterns, int limit) {
        return mapper.categoryCountsByTitleLike(itemTable(), new ArrayList<>(ilikePatterns), limit);
    }

    @Override
    public List<String> distinctCategories() {
        return mapper.distinctCategories(itemTable());
    }
}
