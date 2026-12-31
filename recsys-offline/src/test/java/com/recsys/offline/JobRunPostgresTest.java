package com.recsys.offline;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.persistence.mapper.jobs.JobRunMapper.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** 真数据库中阻塞计算、强制过期和重启，检查慢执行者无权覆盖结果。 */
@Testcontainers
class JobRunPostgresTest {
    @Container static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    static final Plan PLAN = new Plan("a".repeat(64),"local","RELEASE_AUDIT",100,"b".repeat(64),"c".repeat(64),1);
    JobRunService jobs, second;
    JdbcTemplate jdbc;

    @BeforeEach void setup() throws Exception {
        var source = new DriverManagerDataSource(PG.getJdbcUrl(),PG.getUsername(),PG.getPassword());
        jdbc = new JdbcTemplate(source);
        jdbc.execute("DROP SCHEMA IF EXISTS jobs_api_v1,jobs_v1 CASCADE");
        new ResourceDatabasePopulator(new ClassPathResource("db/jobs/V001__job_run.sql"),
                new ClassPathResource("db/jobs/V002__quality.sql"),
                new ClassPathResource("db/jobs/V003__console_contract.sql")).execute(source);
        jdbc.execute("CREATE TABLE jobs_v1.output(run_id uuid PRIMARY KEY, payload text NOT NULL)");
        jobs = new JobRunService(new JobDatabase(source),30);
        second = new JobRunService(new JobDatabase(source),30);
        jobs.register(PLAN);
    }

    class Work implements JobRunService.Work {
        final AtomicInteger calls = new AtomicInteger();
        public Plan plan() { return PLAN; }
        public List<Step> steps() { return List.of(new Step("READ",2), new Step("SUM",1)); }
        public String compute(String step,int part) throws Exception {
            calls.incrementAndGet();
            return step + part;
        }
        public void publish(UUID id,List<Part> parts,long now) {
            assertEquals(List.of("READ0","READ1","SUM0"),parts.stream().map(Part::payload).toList());
            jdbc.update("INSERT INTO jobs_v1.output VALUES (?,?)",id,parts.getLast().payload());
        }
    }
    int count(String table) { return jdbc.queryForObject("SELECT count(*) FROM jobs_v1."+table,Integer.class); }
    String state() { return jdbc.queryForObject("SELECT state FROM jobs_v1.job_run",String.class); }
    List<String> attempts() {
        return jdbc.queryForList("SELECT state FROM jobs_v1.job_attempt ORDER BY fence",String.class);
    }
    void expire() { jdbc.update("UPDATE jobs_v1.job_run SET lease_until=clock_timestamp()-interval '1 second'"); }

    @Test void duplicateFailedRunNeedsExplicitResumeAndOnlyRepeatsUncommittedParts() {
        var crash = new Work() {
            @Override public String compute(String step,int part) throws Exception {
                if (part==1) throw new IllegalStateException("模拟进程中断");
                return super.compute(step,part);
            }
        };
        MDC.put("traceId","prior");
        try {
            assertThrows(PublicErrorException.class,()->jobs.execute(crash,false,0,"cli"));
            assertEquals("prior",MDC.get("traceId"));
        } finally { MDC.clear(); }
        assertEquals("FAILED",state());
        assertEquals(1,count("job_checkpoint"));
        assertEquals(List.of("FAILED","SKIPPED"),jdbc.queryForList(
                "SELECT state FROM jobs_v1.job_step ORDER BY ordinal",String.class));
        Work w = new Work();
        assertThrows(PublicErrorException.class,()->second.execute(w,false,0,"cli"));
        assertThrows(PublicErrorException.class,()->second.execute(w,true,1,"cli"));
        var result = second.execute(w,true,2,"cli");
        assertEquals(4,result.version());
        assertEquals(result,jobs.execute(w,false,0,"xxl/1/2"));
        assertEquals(2,w.calls.get());
        assertEquals(3,count("job_checkpoint"));
        assertEquals(1,count("output"));
        assertEquals(List.of("FAILED","SUCCEEDED"),attempts());
        assertEquals(2,jdbc.queryForObject("SELECT count(DISTINCT trace_id) FROM jobs_v1.job_attempt",Integer.class));
    }

    @Test void inboxReconcilesLostReceiptAndRejectsCrossRunControl() {
        var service=org.mockito.Mockito.mock(ReleaseAuditJob.class);
        var queueDb=jobsDb();
        var queue=new JobCommandQueue(queueDb,"local",service);
        var command=UUID.randomUUID();
        jdbc.update("INSERT INTO jobs_api_v1.job_command(scope,command_id,actor,action,plan_id,expected_version,fingerprint) "+
                "VALUES ('local',?,'op','RUN',?,0,?)",command,PLAN.planId(),PLAN.inputDigest());
        assertEquals("EMPTY",new JobCommandQueue(queueDb,"other",service).drain(false));
        assertEquals("EMPTY",queue.drain(true));
        var mapper=queueDb.sql.getMapper(com.recsys.offline.persistence.mapper.jobs.JobCommandMapper.class);
        var claim=mapper.claim("local",UUID.randomUUID(),false);
        assertEquals(command,claim.commandId());
        var result=jobs.execute(new Work(),false,0,"command/"+command);
        assertEquals("EMPTY",queue.drain(false));
        jdbc.update("UPDATE jobs_api_v1.job_command SET lease_until=now()-interval '1 second'");
        assertEquals("SUCCEEDED",queue.drain(false));
        assertEquals(result.runId(),jdbc.queryForObject("SELECT result_run FROM jobs_api_v1.job_command",UUID.class));
        // 该运行只写入测试输出，没有质量报告，重领后仍须明确提示数据不完整。
        assertEquals(ErrorCode.JOB_DATA_QUALITY_INCOMPLETE.code(),
                jdbc.queryForObject("SELECT reason_code FROM jobs_api_v1.job_command",String.class));
        assertEquals(0,mapper.finish(claim,"REJECTED",null,"JOB_INTERRUPTED"));
        jdbc.update("INSERT INTO jobs_api_v1.job_command(scope,command_id,actor,action,plan_id,requested_run,expected_version,fingerprint) "+
                "VALUES ('local',?,'op','CANCEL',?,?,1,?)",UUID.randomUUID(),PLAN.planId(),UUID.randomUUID(),PLAN.inputDigest());
        assertEquals("REJECTED",queue.drain(true));
        assertEquals("SUCCEEDED",state());
        org.mockito.Mockito.verifyNoInteractions(service);
    }

    private JobDatabase jobsDb() {
        try {
            return new JobDatabase(new DriverManagerDataSource(PG.getJdbcUrl(),PG.getUsername(),PG.getPassword()));
        } catch (Exception failure) { throw new IllegalStateException(failure); }
    }

    @Test void rollbackOfFinalTransactionReusesVerifiedPartsOnly() {
        Work invalid = new Work() {
            @Override public void publish(UUID id,List<Part> parts,long now) {
                super.publish(id,parts,now);
                throw new IllegalStateException("发布校验不通过");
            }
        };
        assertThrows(PublicErrorException.class,()->jobs.execute(invalid,false,0,"cli"));
        assertEquals(0,count("output"));
        assertEquals(3,count("job_checkpoint"));
        Work good = new Work();
        second.execute(good,true,2,"cli");
        assertEquals(0,good.calls.get());
        assertEquals(1,count("output"));
    }

    @Test void tamperedCheckpointCannotBeReused() {
        Work failed = new Work() {
            @Override public void publish(UUID id,List<Part> parts,long now) { throw new IllegalStateException(); }
        };
        assertThrows(PublicErrorException.class,()->jobs.execute(failed,false,0,"cli"));
        jdbc.update("UPDATE jobs_v1.job_checkpoint SET payload='corruption' WHERE part=1");
        assertThrows(PublicErrorException.class,()->second.execute(new Work(),true,2,"cli"));
        assertEquals(0,count("output"));
        assertEquals(List.of("FAILED","FAILED"),attempts());
    }

    class Verified extends Work implements JobRunService.VerifiedWork {
        @Override public void verifySaved(Part part) { }
    }

    /** 长于初始租期仍不能被抢占，且续租不把运行账事务传给计算线程。 */
    @Test void verifiedPartRenewsWhileWaitingAndRestoresTrace() throws Exception {
        var shortLease = new JobRunService(jobsDb(), 2);
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var traces = new java.util.ArrayList<String>();
        var workers = new java.util.HashSet<Thread>();
        var slow = new Verified() {
            @Override public String compute(String step, int part) throws Exception {
                assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager
                        .isActualTransactionActive());
                traces.add(MDC.get("traceId"));
                workers.add(Thread.currentThread());
                MDC.put("traceId", "do-not-propagate");
                if (calls.get() == 0) {
                    reached.countDown();
                    assertTrue(release.await(15, TimeUnit.SECONDS));
                }
                return super.compute(step, part);
            }
        };
        try (var pool = Executors.newSingleThreadExecutor()) {
            var run = pool.submit(() -> shortLease.execute(slow, false, 0, "cli"));
            try {
                assertTrue(reached.await(5, TimeUnit.SECONDS));
                Thread.sleep(2400);
                assertEquals(ErrorCode.JOB_ALREADY_RUNNING, assertThrows(PublicErrorException.class,
                        () -> second.execute(new Work(), true, 1, "cli")).errorCode());
            } finally {
                release.countDown();
            }
            assertEquals("SUCCEEDED", run.get(5, TimeUnit.SECONDS).state());
        }
        assertEquals(1, workers.size());
        assertTrue(workers.iterator().next().join(Duration.ofSeconds(2)));
        var trace = jdbc.queryForObject("SELECT trace_id FROM jobs_v1.job_attempt", String.class);
        assertEquals(List.of(trace, trace, trace), traces);
        assertEquals(1, count("output"));
    }

    /** 取消后无需等待计算自然返回，下一次条件续租失效即中断。 */
    @Test void cancelledVerifiedPartIsInterruptedAndCannotCheckpoint() throws Exception {
        var shortLease = new JobRunService(jobsDb(), 2);
        var reached = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var slow = new Verified() {
            @Override public String compute(String step, int part) throws Exception {
                reached.countDown();
                try {
                    Thread.sleep(12000);
                } catch (InterruptedException stop) {
                    interrupted.countDown();
                    throw stop;
                }
                return super.compute(step, part);
            }
        };
        try (var pool = Executors.newSingleThreadExecutor()) {
            var old = pool.submit(() -> assertThrows(PublicErrorException.class,
                    () -> shortLease.execute(slow, false, 0, "cli")));
            assertTrue(reached.await(5, TimeUnit.SECONDS));
            second.cancel(PLAN.planId(), 1);
            assertTrue(interrupted.await(5, TimeUnit.SECONDS));
            assertEquals(ErrorCode.JOB_LOCK_UNAVAILABLE, old.get(5, TimeUnit.SECONDS).errorCode());
        }
        assertEquals("CANCELLED", state());
        assertEquals(0, count("job_checkpoint"));
        assertEquals(0, count("output"));
    }

    /** 模拟忽略中断的原生调用，迟到结果不能越过后继者的提交。 */
    @Test void deadlineStopsRenewalEvenWhenVerifiedPartIgnoresInterrupts() throws Exception {
        var bounded = new JobRunService(jobsDb(), 5, Duration.ofMillis(500));
        var release = new CountDownLatch(1);
        var exited = new CountDownLatch(1);
        var ignored = new CountDownLatch(1);
        var slow = new Verified() {
            @Override public String compute(String step, int part) throws Exception {
                try {
                    assertTrue(Thread.currentThread().isDaemon());
                    while (release.getCount() != 0) {
                        try {
                            assertTrue(release.await(12, TimeUnit.SECONDS));
                        } catch (InterruptedException stop) {
                            ignored.countDown();
                        }
                    }
                    return super.compute(step, part);
                } finally {
                    exited.countDown();
                }
            }
        };
        try {
            assertEquals(ErrorCode.JOB_INTERRUPTED, assertThrows(PublicErrorException.class,
                    () -> bounded.execute(slow, false, 0, "cli")).errorCode());
            assertEquals(0, ignored.getCount());
            assertEquals(1, exited.getCount());
            assertEquals("FAILED", state());
            assertEquals(0, count("job_checkpoint"));
            assertEquals("SUCCEEDED", second.execute(new Verified(), true, 2, "cli").state());
        } finally {
            release.countDown();
        }
        assertTrue(exited.await(5, TimeUnit.SECONDS));
        assertEquals(List.of("FAILED", "SUCCEEDED"), attempts());
        assertEquals(3, count("job_checkpoint"));
        assertEquals(1, count("output"));
    }

    @Test void onlySuccessorCanPublishAfterLeaseExpiry() throws Exception { interrupt(false); }
    @Test void explicitCancellationStopsFutureWritesAndCannotBeUndoneByOldTrigger() throws Exception { interrupt(true); }

    void interrupt(boolean cancel) throws Exception {
        var reached = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        Work slow = new Work() {
            @Override public String compute(String step,int part) throws Exception {
                if (part==1) {
                    reached.countDown();
                    assertTrue(resume.await(20, TimeUnit.SECONDS));
                }
                return super.compute(step,part);
            }
        };
        try (var pool = Executors.newSingleThreadExecutor()) {
            var old = pool.submit(()->assertThrows(PublicErrorException.class,()->jobs.execute(slow,false,0,"cli")));
            try {
                assertTrue(reached.await(10,TimeUnit.SECONDS));
                var w = new Work();
                assertEquals(ErrorCode.JOB_ALREADY_RUNNING,assertThrows(PublicErrorException.class,
                        ()->second.execute(w,false,0,"cli")).errorCode());
                assertEquals(0,w.calls.get());
                if (cancel) {
                    assertThrows(PublicErrorException.class,()->second.cancel(PLAN.planId(),2));
                    var receipt=second.cancel(PLAN.planId(),1);
                    assertEquals(receipt,second.cancel(PLAN.planId(),1));
                    assertThrows(PublicErrorException.class,()->second.execute(w,true,2,"cli"));
                } else {
                    expire();
                    assertThrows(PublicErrorException.class,()->second.execute(w,false,0,"cli"));
                    assertEquals("SUCCEEDED",second.execute(w,true,1,"cli").state());
                    assertEquals(2,w.calls.get());
                }
            } finally { resume.countDown(); }
            assertEquals(ErrorCode.JOB_LOCK_UNAVAILABLE,old.get(5,TimeUnit.SECONDS).errorCode());
            assertEquals(cancel ? "CANCELLED":"SUCCEEDED",state());
            assertEquals(cancel ? List.of("CANCELLED"):List.of("EXPIRED","SUCCEEDED"),attempts());
            assertEquals(cancel ? 0:1,count("output"));
            assertEquals(cancel ? 1:3,count("job_checkpoint"));
        }
    }
}
