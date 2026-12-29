package com.recsys.behavior.persistence.mapper.primary;

import com.recsys.common.personal.PersonalIdentity;
import com.recsys.common.personal.PersonalSession.Point;
import java.util.List;
import org.apache.ibatis.annotations.Param;

/** 会话状态、命令与事件同源。以完整身份或已锁定的服务端会话号为条件。 */
public interface SessionSignalMapper {
    record Head(String ref,String scope,String traffic,String subject,String source,String device,long userId,
                String policy,long generation,long opened,long idle,long hard,boolean closed) {
        @Override public String toString(){return "Head[policy="+policy+",generation="+generation+"]";}
    }
    record Original(String commandId,String ref,String action,String intent,Integer seq,long generation) {}
    record Saved(PersonalIdentity p,Original original,long now) {}
    record Signal(String ref,int seq,String intent,long generation,long item,String exposure,String category,
                  String kind,long occurred,int duration,long now) {}
    record Current(String ref,long generation,long idle,boolean closed) {}

    /** 单设备最多一个开放会话，不依赖不稳定的 Redis 所有权锁。 */
    boolean serialize(PersonalIdentity p);
    Head current(PersonalIdentity p);
    Head head(@Param("p") PersonalIdentity p,@Param("ref") String ref,@Param("lock") boolean lock);
    int open(Head h);
    int update(Current change);
    Original command(@Param("p") PersonalIdentity p,@Param("id") String id);
    int save(Saved command);
    Signal existing(@Param("ref") String ref,@Param("seq") int seq);
    boolean eligible(@Param("p") PersonalIdentity p,@Param("signal") Signal signal,@Param("traffic") String traffic);
    boolean overlaps(Signal signal);
    int insert(Signal signal);
    List<Point> recent(String ref);
    int erase(String ref);
    List<Head> expired(@Param("scope") String scope,@Param("traffic") String traffic,@Param("now") long now);
    int purge(@Param("scope") String scope,@Param("traffic") String traffic,@Param("now") long now);
    int purgeEvents(@Param("scope") String scope,@Param("traffic") String traffic);
}
