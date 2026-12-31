package com.recsys.recall.persistence.mapper.primary;

import org.apache.ibatis.annotations.Param;

import java.util.List;

/** 召回在主库读取行为和画像；派生向量查询由独立数据源承载。 */
public interface RecallInputMapper {

    /** 时间序列按每个物品最近一次正反馈去重，调用者再转为时间升序。 */
    List<Long> latestPositiveSequence(@Param("userId") long userId, @Param("limit") int limit);

    /** TIGER保留每次正反馈事件，不能复用按物品去重的MIND序列。 */
    List<Long> latestPositiveEvents(@Param("userId") long userId, @Param("limit") int limit);

    /** 旧通道种子保留全评分动作及物品ID排序，与模型序列分开建模。 */
    List<Long> recentPositiveItems(@Param("userId") long userId, @Param("limit") int limit);

    /** v2 先按兴趣过滤，再按最近时刻和物品号倒序取稳定前缀。 */
    List<Long> recentInterestItems(@Param("userId") long userId, @Param("limit") int limit);

    record Signal(long itemId, String action, Double value, long ageSeconds) {}

    /** 使用数据库时间冻结最近一周，同物品最新反馈优先，低分也参与覆盖。 */
    List<Signal> vectorSignals(@Param("user") long user, @Param("personal") String personal);

    /** JSONB 数组保留重复和NULL元素，错误仍由画像读者按原约定降级。 */
    List<String> categories(@Param("userId") long userId);
}
