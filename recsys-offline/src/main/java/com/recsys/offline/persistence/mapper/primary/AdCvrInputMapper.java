package com.recsys.offline.persistence.mapper.primary;

import com.recsys.offline.persistence.model.AdEventSource;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.session.ResultHandler;

import java.util.List;

/** CVR训练读取原主库事件/读仓，最早转化匹配和特征装配由作业保留。 */
public interface AdCvrInputMapper {
    /** requestId保留NULL，原Java字符串拼接形成的匹配键语义不变。 */
    record Conversion(String requestId, long adId, double epoch) { }
    /** 具名点击输入替代Object[]，NULL数值仍读取为0。 */
    record Click(String requestId, long userId, long adId, double epoch, double elapsedDays) { }

    /** 只限制转化已到达，不额外增加起始窗口或要求晚于点击。 */
    void scanConversions(@Param("source") AdEventSource source, ResultHandler<Conversion> handler);
    /** 天数非正时读取全量；保留原未来点击和数据库now()的时区/事务语义。 */
    List<Click> loadClicks(@Param("source") AdEventSource source, @Param("days") int days);

    /** 冻结窗口内的原始身份，不能将缺失的数值折成有效键。 */
    record Event(long id, String kind, String requestId, Long userId, Long adId, java.time.LocalDateTime ts) {}

    /** 防止搜索路径优先级或同名临时表把冻结查询导向另一来源。 */
    record Origin(String databaseName,String schemaName,boolean repeatableRead,boolean readOnly) {}
    Origin origin(@Param("source") AdEventSource source);

    /** 无日期的点击或转化无法证明位于窗口外。 */
    boolean hasUndated(@Param("source") AdEventSource source);

    /** 严格游标跨页，不以最大 ID 充当完整水位。 */
    List<Event> page(@Param("source") AdEventSource source,
                     @Param("start") java.time.LocalDateTime start, @Param("end") java.time.LocalDateTime end,
                     @Param("cursor") Event cursor, @Param("limit") int limit);
}
