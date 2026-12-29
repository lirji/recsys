package com.recsys.user.persistence.mapper;

import com.recsys.common.personal.PersonalIdentity;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/** 所有访问在用户主库中按主体行串行，不能从从库或过期缓存判断授权。 */
public interface PreferenceMapper {
    record Head(long userId,long revision,boolean writeRules,boolean measure,boolean sessions,
                int softTtlSeconds,int blockTtlSeconds,int softPermille) {}
    record Rule(String ruleId,String kind,String targetId,int permille,Long expiresMs,long version) {}
    record Receipt(String commandId,String intent,String kind,String ruleId,long version) {}
    record Mutation(PersonalIdentity person,String commandId,String intent,String kind,String ruleId,
                    String target,int permille,int ttl,long version,String eventId) {}

    /** 读取持有共享锁直到取得完整规则，命令持有独占锁。 */
    Head head(@Param("p") PersonalIdentity person,@Param("write") boolean write);
    /** 限额多读一条，用于发现越界或不完整结果。 */
    List<Rule> live(@Param("p") PersonalIdentity person,@Param("max") int max);
    Receipt receipt(@Param("p") PersonalIdentity person,@Param("id") String id);
    int audit(@Param("p") PersonalIdentity person,@Param("op") String op,@Param("allowed") boolean allowed);
    int expire(@Param("p") PersonalIdentity person,@Param("version") long version);
    int insert(Mutation mutation);
    int renew(Mutation mutation);
    int revoke(Mutation mutation);
    int advance(Mutation mutation);
    int record(Mutation mutation);
    int emit(Mutation mutation);
}
