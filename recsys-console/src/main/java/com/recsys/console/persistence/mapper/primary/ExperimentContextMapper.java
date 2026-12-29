package com.recsys.console.persistence.mapper.primary;

import org.apache.ibatis.annotations.Param;

/** 只读离线作业已发布投影，不直接访问引擎内部表。 */
public interface ExperimentContextMapper {
    /** 敏感读取返回前留存审计。 */
    int audit(@Param("scope")String scope,@Param("actor")String actor,@Param("operation")String operation,@Param("resource")String resource);
    record Published(String digest,String context) {}
    /** 文件和快照必须对应同一发布事务。 */
    Published context(@Param("scope")String scope,@Param("name")String name);
}
