package com.recsys.ad.persistence.mapper.addb;

import com.recsys.ad.persistence.model.DeliveryPilotRows.*;
import org.apache.ibatis.annotations.Param;
import java.util.List;

/** 仅服务隔离试点。处理原资格时无需重读当前拍卖和预算。 */
public interface DeliveryPilotMapper {
    Placement policy(@Param("scope") String scope,@Param("source") String source,@Param("placement") String placement);
    Member member(@Param("scope") String scope,@Param("source") String source,@Param("subject") String subject);
    int start(Operation row);
    Operation operation(@Param("scope") String scope,@Param("id") String id,@Param("lock") boolean lock);
    int finish(@Param("o") Operation o,@Param("state") String state,@Param("reason") String reason);
    int gaps(@Param("scope") String scope,@Param("trial") String trial);
    Frequency frequency(@Param("scope") String scope,@Param("subject") String subject,@Param("owner") long owner,@Param("ad") long ad,@Param("day") int day);
    int create(Qualification row);
    Qualification issued(@Param("scope") String scope,@Param("id") String id);
    Qualification get(@Param("scope") String scope,@Param("ref") String ref,@Param("lock") boolean lock);
    Proof receipt(@Param("scope") String scope,@Param("id") String id);
    int accept(Proof row);
    int visible(@Param("q") Qualification q,@Param("now") long now);
    int close(@Param("q") Qualification q,@Param("state") String state,@Param("settlement") String settlement,@Param("now") long now);
    List<String> expired(@Param("scope") String scope,@Param("now") long now,@Param("limit") int limit);
    int lapse(@Param("scope") String scope,@Param("now") long now,@Param("limit") int limit);
    int append(Event row);
    List<Event> claim(@Param("scope") String scope,@Param("now") long now,@Param("limit") int limit);
    int sent(@Param("e") Event e,@Param("now") long now);
}
