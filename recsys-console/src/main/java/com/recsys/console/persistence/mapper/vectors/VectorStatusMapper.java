package com.recsys.console.persistence.mapper.vectors;

import org.apache.ibatis.annotations.Param;

/** 专用角色只可调用状态函数，无权读取向量或评分。 */
public interface VectorStatusMapper {
    /** 未发布或版本不符返回空，只有可见版本能产生确定的存在性结论。 */
    Boolean present(@Param("version") String version, @Param("user") long user);
}
