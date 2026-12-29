package com.recsys.ad.persistence.mapper.addb;

import com.recsys.ad.persistence.model.FinanceRows.*;
import org.apache.ibatis.annotations.Param;
import java.util.List;

/** 每笔改变以账户行串行化。渠道验真、外部提交、日结读数使用独立调用。 */
public interface FinanceMapper {
    long now();
    Account lock(Key row);
    Account balance(Key row);
    int move(Movement row);
    int record(Movement row);
    Command command(@Param("k") Key k,@Param("id") String id);
    int insert(Command row);
    int transition(@Param("c") Command c,@Param("state") String state,@Param("now") long now);
    long allocated(@Param("k") Key k,@Param("original") String original);
    int enqueue(Command row);
    List<Pending> pending(@Param("scope") String scope,@Param("now") long now,@Param("limit") int limit);
    int attempt(@Param("c") Command c,@Param("now") long now);
    int finish(Command row);
    int post(Posting row);
    Posting entry(@Param("k") Key k,@Param("id") String id);
    List<Posting> entries(@Param("k") Key k,@Param("cursor") long cursor,@Param("limit") int limit);
    List<Command> commands(@Param("k") Key k,@Param("cursor") String cursor,@Param("limit") int limit);
    List<Period> periods(@Param("k") Key k,@Param("cursor") int cursor,@Param("limit") int limit);
    Period period(@Param("k") Key k,@Param("day") int day);
    Totals totals(@Param("k") Key k,@Param("day") int day,@Param("endMs") long endMs);
    int statement(Period row);
    int close(Period row);
    List<DayEnd> dueDays(@Param("scope") String scope,@Param("today") int today,
                         @Param("after") long after,@Param("limit") int limit);
    Channel result(@Param("k") Key k,@Param("id") String id);
    int send(Channel row);
    int report(@Param("k") Key k,@Param("id") String id,@Param("day") int day);
}
