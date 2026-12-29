package com.recsys.ad.trade;

import com.recsys.ad.persistence.mapper.addb.TrialMapper;
import com.recsys.ad.trade.TrialAssignmentService.*;
import com.recsys.common.error.PublicErrorException;
import com.recsys.persistence.spring.SpringSqlSessions;
import org.junit.jupiter.api.*;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

import static com.recsys.ad.trade.PilotStore.digest;
import static org.junit.jupiter.api.Assertions.*;

/** 使用真实唯一约束、只读核账与分配重放。每个测试有独立试验号。 */
@Testcontainers
class TrialAssignmentPostgresTest {
    @Container static final PostgreSQLContainer<?> DB=new PostgreSQLContainer<>("postgres:16-alpine");
    static final String MODEL="d".repeat(64);
    static PilotStore store;
    static TrialMapper sql;
    static JdbcTemplate jdbc;
    static TrialAssignmentService trial;
    String code=UUID.randomUUID().toString();

    @BeforeAll static void install() throws Exception {
        var ds=new DriverManagerDataSource(DB.getJdbcUrl(),DB.getUsername(),DB.getPassword());
        jdbc=new JdbcTemplate(ds);
        jdbc.execute(new ClassPathResource("db/ad-trial/V001__assignment.sql").getContentAsString(StandardCharsets.UTF_8));
        var sessions=new SqlSessionTemplate(SpringSqlSessions.create(ds,"classpath*:mapper/ad/addb/**/*.xml"));
        store=new PilotStore(sessions,ds,"local");
        sql=sessions.getMapper(TrialMapper.class);
        trial=new TrialAssignmentService(store);
    }

    private void register(long horizon) {
        long now=sql.now();
        jdbc.update("""
                INSERT INTO ad_trial_v1.policy(scope,trial,source,advertiser_id,objective,outcome_source,approval,traffic,
                salt,model_sha,start_ms,end_ms,horizon_ms,treatment_bps,validation_bps,tolerance_bps,minimum_arm,
                admission,observation,review)
                VALUES('local',?,'app',9,'visit','independent','test','ISOLATED',?,?,?,?,?,5000,5000,1000,3,true,true,true)
                """,code,"a".repeat(64),MODEL,now-10000,now+60000,horizon);
    }

    private Candidate candidate(String user) {
        return new Candidate(code,"app",9,digest(user),UUID.randomUUID(),18,digest("slot"),MODEL,4567);
    }

    @Test void concurrentFirstEnrollmentSurvivesLostReplyAndStop() throws Exception {
        register(86400000);
        var original=candidate("user");
        var start=new CountDownLatch(1);
        try(var pool=Executors.newFixedThreadPool(6)) {
            var pending=new ArrayList<Future<Assignment>>();
            for(int i=0;i<10;i++) {
                var current=i%2==0?original:candidate("user");
                pending.add(pool.submit(()->{start.await();return trial.enter(current);}));
            }
            start.countDown();
            var canonical=pending.getFirst().get(20,TimeUnit.SECONDS);
            assertNotEquals(Arm.UNKNOWN,canonical.arm());
            assertEquals(86400000,canonical.matureMs()-canonical.firstMs());
            for(var future:pending) assertEquals(canonical,future.get(20,TimeUnit.SECONDS));
            assertEquals(1,count("participant"));
            assertEquals(6,count("opportunity"));
            assertThrows(PublicErrorException.class,()->trial.enter(new Candidate(code,"app",9,original.subject(),
                    original.id(),19,original.slotDigest(),MODEL,4567)));
            assertThrows(PublicErrorException.class,()->trial.enter(new Candidate(code,"other",9,original.subject(),
                    original.id(),18,original.slotDigest(),MODEL,4567)));
            jdbc.update("UPDATE ad_trial_v1.policy SET admission=false WHERE trial=?",code);
            assertEquals(canonical,new TrialAssignmentService(store).enter(original));
            assertThrows(PublicErrorException.class,()->trial.enter(candidate("new")));
            assertThrows(PublicErrorException.class,()->store.tx.execute(t->trial.forReservation(original)));
            assertThrows(DataAccessException.class,()->jdbc.update("UPDATE ad_trial_v1.policy SET treatment_bps=6000 WHERE trial=?",code));
        }
    }

    @Test void unavailableStorageLeavesNoPrivilegeOrPartialParticipant() {
        register(86400000);
        var c=candidate("unknown");
        jdbc.execute("ALTER TABLE ad_trial_v1.opportunity ADD CONSTRAINT reject_current CHECK(operation_id<>'"+c.id()+"') NOT VALID");
        try {
            assertEquals(Arm.UNKNOWN,trial.enter(c).arm());
            assertEquals(0,count("opportunity"));
            assertEquals(0,count("participant"));
            assertThrows(PublicErrorException.class,()->store.tx.execute(t->trial.forReservation(c)));
        } finally { jdbc.execute("ALTER TABLE ad_trial_v1.opportunity DROP CONSTRAINT reject_current"); }
        assertNotEquals(Arm.UNKNOWN,trial.enter(c).arm());
    }

    @Test void noShowAtBothBoundariesAndMatureIndependentNegatives() throws Exception {
        register(1000);
        var p=sql.policy("local",code);
        int pick=0;
        while(TrialAssignmentService.draw(p,"assignment",digest("u"+pick))<5000) pick++;
        var subject="u"+pick;
        var c=candidate(subject);
        var a=trial.enter(c);
        assertEquals(Arm.CONTROL,a.arm());
        assertThrows(PublicErrorException.class,()->store.tx.execute(t->trial.forReservation(c)));
        var control=sql.find("local",c.id().toString());
        for(String k:List.of("RESERVE","VISIBLE","CHARGE"))
            assertThrows(DataAccessException.class,()->sql.activity(control,k,k.equals("VISIBLE")?0:1000,sql.now()));
        assertEquals(0,count("activity"));
        assertTrue(trial.review(code,MODEL).blockers().contains("MISSING_OUTCOME"));
        var negative=new Observation(code,c.subject(),UUID.randomUUID(),false,null,a.matureMs(),"b".repeat(64));
        assertThrows(PublicErrorException.class,()->trial.observe("app",9,"visit",negative));
        assertThrows(PublicErrorException.class,()->trial.observe("independent",9,"visit",
                new Observation(code,c.subject(),UUID.randomUUID(),false,null,a.matureMs()-1,"b".repeat(64))));
        long timeout=System.nanoTime()+TimeUnit.SECONDS.toNanos(6);
        while(sql.now()<a.matureMs() && System.nanoTime()<timeout) Thread.sleep(25);
        assertThrows(PublicErrorException.class,()->trial.observe("independent",9,"visit",
                new Observation(code,c.subject(),UUID.randomUUID(),true,a.matureMs(),a.matureMs(),"b".repeat(64))));
        trial.observe("independent",9,"visit",negative);
        trial.observe("independent",9,"visit",negative);
        assertEquals(0,trial.review(code,MODEL).missing());
        assertThrows(PublicErrorException.class,()->trial.observe("independent",9,"visit",
                new Observation(code,c.subject(),UUID.randomUUID(),true,a.firstMs(),a.matureMs(),"b".repeat(64))));
        assertThrows(PublicErrorException.class,()->trial.enter(candidate(subject)));
        jdbc.update("UPDATE ad_trial_v1.policy SET observation=false,review=false WHERE trial=?",code);
        trial.observe("independent",9,"visit",negative);
        assertThrows(PublicErrorException.class,()->trial.review(code,MODEL));
        assertEquals(1,count("outcome"));
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM ad_trial_v1."+table+" WHERE trial=?",Integer.class,code);
    }
}
