package com.recsys.offline.persistence.mapper.primary;

import org.apache.ibatis.annotations.Param;
import java.util.List;

/** 同一统计快照内保存不可变分段与受管报表。 */
public interface ExperimentReportMapper {
    record Run(String scope,String runId,String fileName,String source,String scene,String zone,long fromMs,long toMs,String digest,byte[] content,int preDays) {}
    record Staged(String fileName,String digest,byte[] content) {}
    /** 固定作业时区和查询上界。 */
    long cutoff(@Param("zone")String zone);
    /** 只允许首次登记。 */
    int prepare(@Param("r")Run run);
    /** 冻结统计窗口交集，超过上限由检查约束拒绝。 */
    int capture(@Param("r")Run run);
    /** 读取因进程退出尚未发布的文件。 */
    List<Staged> pending(@Param("scope")String scope);
    /** 锁定同一文件，验证其发布身份。 */
    String lock(@Param("scope")String scope,@Param("name")String name,@Param("digest")String digest);
    /** 与结构化报表同事务完成发布。 */
    int publish(@Param("scope")String scope,@Param("name")String name);
}
