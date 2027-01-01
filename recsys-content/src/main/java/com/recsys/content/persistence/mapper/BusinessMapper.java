package com.recsys.content.persistence.mapper;

import org.apache.ibatis.annotations.Param;

import java.util.List;

/** 仅用于已迁移的单组织主库。投影只读，命令回执由业务事务写入。 */
public interface BusinessMapper {
    /** 不从请求取组织。主库未绑定或与授权部署不符时拒绝读写。 */
    boolean bound(String scope);

    List<String> rows(@Param("scope") String scope, @Param("kind") String kind);

    /** 同一语句生成筛选集合摘要和当前页，避免跨查询读到不同物料版本。 */
    String itemPage(
            @Param("filters") java.util.Map<String, String> filters,
            @Param("offset") int offset,
            @Param("take") int take);

    String batch(
            @Param("scope") String scope, @Param("kind") String kind, @Param("ref") String ref);

    /** 仅回查当前主体的脱敏摘要，原始意图不离开服务。 */
    List<String> recent(
            @Param("scope") String scope,
            @Param("actor") String actor,
            @Param("domain") String domain,
            @Param("resource") String resource,
            @Param("imports") boolean imports);

    String receipt(
            @Param("scope") String scope, @Param("actor") String actor, @Param("id") String id);

    int record(
            @Param("scope") String scope,
            @Param("actor") String actor,
            @Param("id") String id,
            @Param("intent") String intent,
            @Param("result") String result);

    int publish(@Param("id") long id, @Param("version") long version, @Param("live") boolean live);

    List<Long> allowed(@Param("ids") List<Long> ids);

    /** 按组织串行化运营命令，读与预览不加写锁。 */
    String lockOperations(String scope);

    /** 从不可变命令日志按版本回读配置，仅返回允许展示的配置和版本。 */
    List<String> configurations(@Param("scope") String scope, @Param("domain") String domain,
                                @Param("scene") String scene,@Param("version") String version);

    String checkpoint(@Param("scope") String scope, @Param("ref") String ref);

    int advance(
            @Param("scope") String scope,
            @Param("ref") String ref,
            @Param("digest") String digest,
            @Param("actor") String actor,
            @Param("position") int position,
            @Param("state") String state);

    int append(
            @Param("id") long id, @Param("title") String title, @Param("category") String category);

    boolean exists(long id);
}
