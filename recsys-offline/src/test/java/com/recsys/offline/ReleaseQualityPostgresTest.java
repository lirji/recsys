package com.recsys.offline;

import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.ReleaseQuality.Count;
import com.recsys.offline.ReleaseQuality.Evidence;
import com.recsys.offline.persistence.mapper.jobs.JobRunMapper.*;
import com.recsys.offline.persistence.mapper.jobs.ReleaseQualityMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** 使用两套独立状态验证巡检完成与准入结论、迟到窗口、去重与过期再开。 */
@Testcontainers
class ReleaseQualityPostgresTest {
    @Container static final PostgreSQLContainer<?> PG=new PostgreSQLContainer<>("postgres:16-alpine");
    JobDatabase db;
    JdbcTemplate jdbc;
    ReleaseQualityMapper quality;
    long now;
    static final String SHA="a".repeat(64);

    @BeforeEach void prepare() throws Exception {
        var source=new DriverManagerDataSource(PG.getJdbcUrl(),PG.getUsername(),PG.getPassword());
        jdbc=new JdbcTemplate(source);
        jdbc.execute("DROP SCHEMA IF EXISTS jobs_v1 CASCADE");
        new ResourceDatabasePopulator(new ClassPathResource("db/jobs/V001__job_run.sql"),
                new ClassPathResource("db/jobs/V002__quality.sql")).execute(source);
        db=new JobDatabase(source);
        quality=db.sql.getMapper(ReleaseQualityMapper.class);
        now=Instant.now().getEpochSecond()-20;
    }

    UUID publish(int revision,long window,Map<String,Count> overrides,Set<String> unknown) {
        String pin=JobRunService.hash((revision+"/"+window).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var plan=new ReleaseAuditPlan(1,"RELEASE_AUDIT","local","catalog",window,revision,ReleaseAuditPlan.POLICY,
                SHA,1,"local:00000000-0000-0000-0000-000000000001",SHA,"none",SHA,SHA,SHA,SHA);
        var release=new ReleaseAuditWork(pin,plan,db,null);
        var service=new JobRunService(db,60);
        service.register(release.plan());
        return service.execute(new JobRunService.Work() {
            public Plan plan() { return release.plan(); }
            public List<Step> steps() { return release.steps(); }
            public String compute(String source,int part) throws Exception {
                var counts=new HashMap<String,Count>();
                for (var rule:ReleaseQuality.rules(source)) {
                    counts.put(rule.key(),overrides.getOrDefault(rule.key(),new Count(rule.direction().equals("MIN")?1:0,1)));
                }
                return ReleaseAuditPlan.JSON.writeValueAsString(new Evidence(source,now,now+900,!unknown.contains(source),counts));
            }
            public void publish(UUID id,List<Part> parts,long time) { release.publish(id,parts,time); }
        },false,0,"cli").runId();
    }
    List<String> alerts() {return jdbc.queryForList("SELECT event FROM jobs_v1.quality_alert ORDER BY event_id",String.class);}

    @Test void optionalMismatchOnlyBlocksItsStrategyAndLateSuccessCannotRecover() {
        var failure=Map.of("MEMBER_MATCH/ONNX",new Count(1,2));
        var id=publish(1,now,failure,Set.of());
        assertTrue(quality.baseReady(id));
        assertEquals(List.of("ONNX"),quality.blocked(id));
        publish(2,now,failure,Set.of());
        publish(1,now-10,Map.of(),Set.of());
        assertEquals(List.of("OPEN"),alerts());
        var success=publish(3,now,Map.of(),Set.of());
        assertTrue(quality.blocked(success).isEmpty());
        assertEquals(List.of("OPEN","RECOVER"),alerts());
        assertEquals("BREACHED",jdbc.queryForObject(
                "SELECT status FROM jobs_v1.quality_metric WHERE run_id=? AND metric='MEMBER_MATCH'",String.class,id));
        jdbc.update("UPDATE jobs_v1.quality_metric SET valid_until=1 WHERE run_id=? AND metric='USER_NONDEFAULT'",success);
        assertFalse(quality.baseReady(success));
        assertEquals(0,quality.expire("another"));
        assertEquals(1,quality.expire("local"));
        assertEquals(0,quality.expire("local"));
        assertEquals(List.of("OPEN","RECOVER","OPEN"),alerts());
    }

    @Test void missingZeroUnknownAndExpiredAreNotHealthy() {
        var id=publish(1,now,Map.of("RATINGS/ALL",new Count(0,0),"ITEM_NONDEFAULT/ALL",new Count(0,100)),Set.of("RECALL"));
        assertFalse(quality.baseReady(id));
        assertEquals(Set.of("TWO_TOWER","MULTI_INTEREST","TIGER","GRAPH"),new HashSet<>(quality.blocked(id)));
        assertEquals(List.of("BREACHED","NO_DATA","UNKNOWN"),jdbc.queryForList(
                "SELECT DISTINCT status FROM jobs_v1.quality_metric WHERE status!='PASSED' ORDER BY status",String.class));
        var stale=publish(1,now-901,Map.of(),Set.of());
        assertFalse(quality.baseReady(stale));
        assertFalse(quality.baseReady(UUID.randomUUID()));
        var healthy=publish(2,now,Map.of(),Set.of());
        assertTrue(quality.baseReady(healthy));
        jdbc.update("DELETE FROM jobs_v1.quality_metric WHERE metric='AGE_SECONDS' AND run_id=?",healthy);
        assertFalse(quality.baseReady(healthy));
    }

    @Test void badCountsAndStaleEvidenceNeverBecomePass() {
        var invalid=new Evidence("DATASET",now,now+1,true,Map.of("RATINGS/ALL",new Count(2,1)));
        assertEquals("UNKNOWN",ReleaseQuality.evaluate(invalid,now,now).getLast().status());
        assertThrows(PublicErrorException.class,()->ReleaseQuality.evaluate(invalid,now+1,now));
        var old=new Evidence("DATASET",now-100,now-1,true,Map.of("MOVIES/ALL",new Count(1,1)));
        assertEquals("STALE",ReleaseQuality.evaluate(old,now,now).getFirst().status());
    }
}
