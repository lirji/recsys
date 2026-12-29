package com.recsys.behavior.events;

import com.recsys.common.constant.ActionType;
import com.recsys.persistence.spring.SpringSqlSessions;
import com.recsys.recengine.filter.*;
import com.recsys.recengine.persistence.mapper.primary.EngineBehaviorMapper;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/** 使用与实际可靠接受、引擎回查相同的 Mapper，验证旧库回填和后续版本在同一事务中可见。 */
@Testcontainers
class FeedbackGenerationTest {
    @Container static final PostgreSQLContainer<?> PG=new PostgreSQLContainer<>("postgres:16-alpine");

    @Test void committedMembershipDrivesRevisionNotRetryCount() throws Exception {
        var f=new BehaviorEventsFixture(PG,true);
        var primary=new SqlSessionTemplate(SpringSqlSessions.create(f.ds,"classpath*:mapper/recengine/primary/EngineBehaviorMapper.xml"));
        var source=new DbSeenItemsSource(primary.getMapper(EngineBehaviorMapper.class));
        assertTrue(source.generation(7).isEmpty());
        f.jdbc.update("INSERT INTO user_behavior(user_id,item_id,action) VALUES(8,10,'LIKE'),(8,10,'PLAY'),(8,2,'IMPRESSION')");
        f.jdbc.execute(new ClassPathResource("db/feedback/V001__seen_generation.sql").getContentAsString(StandardCharsets.UTF_8));
        assertEquals(1,source.generation(8).orElseThrow().members());
        var before=source.generation(7).orElseThrow();
        assertEquals(0,before.generation());
        f.impression("fast");
        assertEquals(before,source.generation(7).orElseThrow());
        assertFalse(source.intersects(7,List.of(42L,65L)).orElseThrow());
        f.jdbc.update("ALTER TABLE behavior_event_outbox ADD CONSTRAINT reject_event CHECK(false) NOT VALID");
        assertThrows(RuntimeException.class,()->f.service().record(f.event(ActionType.CLICK,"fast")));
        assertEquals(before,source.generation(7).orElseThrow());
        assertFalse(source.intersects(7,List.of(42L)).orElseThrow());
        f.jdbc.update("ALTER TABLE behavior_event_outbox DROP CONSTRAINT reject_event");
        var behavior=f.service();
        var click=f.event(ActionType.CLICK,"fast");
        long start=System.nanoTime();
        behavior.record(click);
        long accepted=System.nanoTime();
        assertTrue(source.intersects(7,List.of(42L,65L)).orElseThrow());
        var after=source.generation(7).orElseThrow();
        long observed=System.nanoTime();
        System.out.println("FEEDBACK_DB accepted_us="+(accepted-start)/1000+" visible_after_us="+(observed-accepted)/1000);
        assertEquals(1,after.generation());assertEquals(1,after.members());
        behavior.record(click);
        assertEquals(after,source.generation(7).orElseThrow());
        assertEquals(1,f.count("behavior_event_outbox"));
        try(var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            var jobs=new ArrayList<Future<?>>();
            for(int i=0;i<8;i++) jobs.add(pool.submit(()->behavior.record(f.event(ActionType.PLAY,null))));
            for(var job:jobs) job.get(15,TimeUnit.SECONDS);
        }
        assertEquals(after,source.generation(7).orElseThrow());
        f.jdbc.update("DELETE FROM user_behavior WHERE user_id=8 AND action='LIKE'");
        assertEquals(1,source.generation(8).orElseThrow().members());
        f.jdbc.update("UPDATE user_behavior SET item_id=99 WHERE user_id=8 AND action='PLAY'");
        var moved=source.generation(8).orElseThrow();
        assertEquals(3,moved.generation());assertEquals(1,moved.members());
        assertFalse(source.intersects(8,List.of(10L,2L)).orElseThrow());
        assertTrue(source.intersects(8,List.of(99L)).orElseThrow());
        f.jdbc.update("DELETE FROM user_behavior WHERE user_id=8");
        assertEquals(0,source.generation(8).orElseThrow().members());
        f.jdbc.execute("TRUNCATE user_behavior CASCADE");
        var reset=source.generation(7).orElseThrow();
        assertNotEquals(before.epoch(),reset.epoch());assertEquals(0,reset.members());
    }
}
