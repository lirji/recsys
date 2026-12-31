package com.recsys.offline.persistence.mapper.dataset;

import org.apache.ibatis.annotations.Param;
import java.util.List;

/** 仅供独立训练库使用。序号对应已校验文件位置，不能用事件时间代替。 */
public interface DatasetMapper {
    record Header(String datasetId, long cutoffSeconds, int movieCount, int ratingCount) {}
    record Progress(int committed, boolean published) {}
    record Movie(int rowNo, long itemId, String title, String genres) {}
    record Rating(int rowNo, long userId, long itemId, int halfStars, long eventSeconds) {}

    record Sample(int rowNo, long userId, long itemId, double rating, String category, long eventSeconds) {}
    record Frequency(String word, long documents) {}
    record Lexeme(String raw, String lexeme) {}
    record Document(long itemId, String content, List<String> words) {}

    /** 已核验的快照按物品号分片，交给训练库的同一词典做文档内去重。 */
    List<Document> documents(@Param("movies") List<Movie> movies);

    /** 文档频率与查询侧共用 PostgreSQL english 词干规则，只读冻结目录。 */
    List<Frequency> frequencies(@Param("id") String id);
    /** 原始标题与首分类用作分词别名。 */
    List<String> corpus(@Param("id") String id);
    /** 一次只处理一页词项，过滤停用词和多词干结果。 */
    List<Lexeme> lexemes(@Param("tokens") List<String> tokens);

    /** 只读取已发布版本，按原行号取确定顺序。 */
    List<Sample> samples(@Param("id") String id, @Param("cutoff") long cutoff,
                         @Param("after") int after, @Param("limit") int limit);

    /** 按已冻结原始行号只取本次需要重算的评分及其首分类。 */
    List<Sample> affectedSamples(@Param("id") String id, @Param("cutoff") long cutoff,
                                 @Param("rows") Integer[] rows);

    /** 同摘要并发创建仅一方成功。 */
    int create(Header header);
    /** 核对不可变头并锁定版本，串行处理同一批次。 */
    Progress lock(Header header);
    /** 追加尚未提交的影片区间。 */
    int movies(@Param("id") String id, @Param("rows") List<Movie> rows);
    /** 追加尚未提交的评分区间。 */
    int ratings(@Param("id") String id, @Param("rows") List<Rating> rows);
    /** 与追加写处于同一事务，按旧位置推进。 */
    int advance(@Param("id") String id, @Param("before") int before, @Param("after") int after);
    /** 逐页核对已落库影片。 */
    List<Movie> readMovies(@Param("id") String id, @Param("after") int after, @Param("limit") int limit);
    /** 逐页核对已落库评分。 */
    List<Rating> readRatings(@Param("id") String id, @Param("after") int after, @Param("limit") int limit);
    /** 全量核对后一次发布，历史版本继续可读。 */
    int publish(String id);
}
