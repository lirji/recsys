package com.recsys.offline.persistence.mapper.dataset;

import com.recsys.offline.persistence.mapper.dataset.DatasetMapper.Header;
import com.recsys.offline.persistence.mapper.dataset.DatasetMapper.Movie;
import com.recsys.offline.persistence.mapper.dataset.DatasetMapper.Rating;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/** 独立训练库只读检查。区间左闭右开，末片没有上界，避免最大长整数加一溢出。 */
public interface DatasetCheckMapper {
    record Range(long lower, Long upper, int limit) {}

    /** 头与物理行数都应匹配，不能让发布视图的行号过滤掩盖多余记录。 */
    boolean valid(@Param("h") Header header);

    /** 按原始影片号扫描目录分区。 */
    List<Movie> movies(@Param("h") Header header, @Param("r") Range range);

    /** 同一主体的全部评分始终在同一分区内按物品号检查。 */
    List<Rating> ratings(@Param("h") Header header, @Param("r") Range range);
}
