package com.recsys.console.persistence.mapper.primary;

import java.math.BigDecimal;
import java.util.List;
import org.apache.ibatis.annotations.Param;

/** 体验库仅保留批准政策和分钟级汇总，身份与样本不能关联。 */
public interface ExperienceMapper {
    record Policy(String version, BigDecimal rate, int byteLimit, int buildLimit, int actorLimit,
                  String routes, String metrics) {}
    record Bucket(String build, String routeTemplate, String metric, String valueBucket, String resultClass,
                  String deviceClass) {}
    record Row(String build, String routeTemplate, String metric, String valueBucket, String resultClass,
               String deviceClass, long count) {}

    /** 持有策略锁直到整批提交，撤销与最后一次准入有明确先后。 */
    Policy lockApproved(@Param("scope") String scope, @Param("build") String build);
    long minute();
    boolean overdue(@Param("scope") String scope);
    long used(@Param("scope") String scope, @Param("build") String build, @Param("minute") long minute);
    int add(@Param("scope") String scope, @Param("version") String version, @Param("minute") long minute,
            @Param("bucket") Bucket bucket, @Param("count") int count);
    List<String> readable(@Param("scope") String scope);
    List<Row> summary(@Param("scope") String scope, @Param("builds") List<String> builds,
                      @Param("from") long from, @Param("to") long to);
    /** 短事务分批清理。 */
    record Purge(String version,long earliestExpiryMs,int deleted) {}
    List<Purge> purge(@Param("scope") String scope);
}
