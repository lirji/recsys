package com.recsys.offline;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;

import com.recsys.persistence.spring.SpringSqlSessions;
import org.mybatis.spring.SqlSessionTemplate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.junit.jupiter.api.Assertions.*;

/** 独立 PostgreSQL 容器验证同库、异库的分页、接管和来源释放。 */
@Testcontainers
class SyncBehaviorLogPostgresTest {
    @Container static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @Container static final PostgreSQLContainer<?> REMOTE = new PostgreSQLContainer<>("postgres:16-alpine");
    JdbcTemplate target, source, admin, sourceAdmin;
    SyncBehaviorLogJob job;

    @BeforeEach void prepare() throws Exception {
        admin = new JdbcTemplate(new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword()));
        admin.execute("DROP SCHEMA IF EXISTS target_store CASCADE; CREATE SCHEMA target_store");
        sourceAdmin = new JdbcTemplate(new DriverManagerDataSource(REMOTE.getJdbcUrl(), REMOTE.getUsername(), REMOTE.getPassword()));
        sourceAdmin.execute("DROP SCHEMA IF EXISTS source_store CASCADE; CREATE SCHEMA source_store");
        target = jdbc("target_store"); source = jdbc("source_store");
        for (var db : new JdbcTemplate[]{target, source}) {
            db.execute("""
                    CREATE TABLE user_behavior(id bigint PRIMARY KEY, user_id bigint, item_id bigint,
                        action text, value double precision, scene text, bucket text, ts timestamp,
                        position integer, exposure_id text);
                    COMMENT ON TABLE user_behavior IS '独占行为同步源';
                    COMMENT ON COLUMN user_behavior.id IS '原递增水位';
                    COMMENT ON COLUMN user_behavior.user_id IS '可空用户身份';
                    COMMENT ON COLUMN user_behavior.item_id IS '可空物品身份';
                    COMMENT ON COLUMN user_behavior.action IS '行为类型';
                    COMMENT ON COLUMN user_behavior.value IS '可空行为值';
                    COMMENT ON COLUMN user_behavior.scene IS '原来源';
                    COMMENT ON COLUMN user_behavior.bucket IS '可空实验桶';
                    COMMENT ON COLUMN user_behavior.ts IS '原发生时间，精确到微秒';
                    COMMENT ON COLUMN user_behavior.position IS '可空位置';
                    COMMENT ON COLUMN user_behavior.exposure_id IS '可空原曝光标识';
                    """);
        }
        var targetSessions = new SqlSessionTemplate(SpringSqlSessions.create(target.getDataSource(),
                "classpath*:mapper/offline/primary/**/*.xml"));
        var sourceSessions = new SqlSessionTemplate(SpringSqlSessions.create(source.getDataSource(),
                "classpath*:mapper/offline/source/BehaviorCopySourceMapper.xml"));
        assertFalse(targetSessions.getConfiguration().hasStatement(
                "com.recsys.offline.persistence.mapper.source.BehaviorCopySourceMapper.page"));
        job = new SyncBehaviorLogJob(targetSessions) {
            @Override SqlSessionTemplate buildSourceSessions(String name) {
                assertEquals("isolated", name);
                return sourceSessions;
            }
        };
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void nextEpochReconcilesLateCommitAndIgnoresRollbackHole(boolean remote) throws Exception {
        JdbcTemplate origin = remote ? source : target;
        var args = new DefaultApplicationArguments(remote ? new String[]{"--source-db=isolated"} : new String[0]);
        // synthetic_parallel_v1/user_behavior.csv 首两行，保留来源字段和事件时间。
        origin.execute("CREATE SEQUENCE behavior_ids; ALTER TABLE user_behavior ALTER id SET DEFAULT nextval('behavior_ids')");
        try (var low = origin.getDataSource().getConnection(); var first = low.createStatement()) {
            low.setAutoCommit(false);
            first.execute("""
                    INSERT INTO user_behavior VALUES(DEFAULT,72000129,73001000,'IMPRESSION',1,'parallel-feed',
                        'recall:base;rank:v1;rerank:mmr','2026-12-18 12:02:09',1,'px-129-0')""");
            origin.execute("""
                    INSERT INTO user_behavior VALUES(DEFAULT,72000129,73000097,'IMPRESSION',1,'parallel-feed',
                        'recall:base;rank:v1;rerank:mmr','2026-12-18 13:02:09',2,'px-129-1')""");
            job.run(args);
            assertEquals(java.util.List.of(2L), ids());
            low.commit();
            job.run(args);
            assertEquals(java.util.List.of(1L, 2L), ids());
            assertEquals(1, target.queryForObject("SELECT repaired FROM behavior_sync_checkpoint", Integer.class));
            first.execute("INSERT INTO user_behavior DEFAULT VALUES");
            origin.execute("INSERT INTO user_behavior DEFAULT VALUES");
            low.rollback();
        }
        job.run(args);
        job.run(args);
        assertEquals(java.util.List.of(1L, 2L, 4L), ids());
        assertEquals(origin.queryForList("SELECT * FROM user_behavior ORDER BY id"),
                target.queryForList("SELECT * FROM behavior_log ORDER BY id"));
        String summary = "SELECT action,count(*),count(*) FILTER(WHERE exposure_id IS NULL) unattributed,min(ts),max(ts) FROM ";
        assertEquals(origin.queryForList(summary + "user_behavior GROUP BY action ORDER BY action"),
                target.queryForList(summary + "behavior_log GROUP BY action ORDER BY action"));
    }

    @Test void fullRefusesUnexpectedEmptySource() {
        target.execute("INSERT INTO user_behavior(id) VALUES(1)");
        job.run(new DefaultApplicationArguments());
        target.execute("DELETE FROM user_behavior");
        assertThrows(PublicErrorException.class, () -> job.run(new DefaultApplicationArguments("--full")));
        assertEquals(java.util.List.of(1L), ids());
    }

    @Test void interruptedFullKeepsHistoricalRowsReadableDuringCopy() throws Exception {
        target.execute("INSERT INTO user_behavior(id) VALUES(1)");
        job.run(new DefaultApplicationArguments());
        target.execute("INSERT INTO user_behavior(id) SELECT generate_series(2,2001)");
        var reader = jdbc("target_store");
        var sessions = new SqlSessionTemplate(SpringSqlSessions.create(target.getDataSource(),
                "classpath*:mapper/offline/primary/**/*.xml"));
        var crashed = new SyncBehaviorLogJob(sessions) {
            @Override void afterPageCommitted(com.recsys.offline.persistence.mapper.primary.BehaviorLogMapper.Checkpoint c) {
                reader.setQueryTimeout(2);
                assertEquals(1, reader.queryForObject("SELECT count(*) FROM behavior_log", Integer.class));
                throw new SimulatedExit();
            }
        };
        assertThrows(SimulatedExit.class, () -> crashed.run(new DefaultApplicationArguments("--full")));
        assertEquals(java.util.List.of(1L), ids());
    }

    private SyncBehaviorLogJob duringCopy(Runnable fault) throws Exception {
        var sessions = new SqlSessionTemplate(SpringSqlSessions.create(target.getDataSource(),
                "classpath*:mapper/offline/primary/**/*.xml"));
        return new SyncBehaviorLogJob(sessions) {
            boolean injected;
            @Override SqlSessionTemplate buildSourceSessions(String name) { return job.buildSourceSessions(name); }
            @Override void afterPageCommitted(com.recsys.offline.persistence.mapper.primary.BehaviorLogMapper.Checkpoint c) {
                if (!injected) {
                    injected = true;
                    fault.run();
                }
            }
        };
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void snapshotThenCatchupAndReplayFromBackup(boolean remote) throws Exception {
        var origin = remote ? source : target;
        var incremental = new DefaultApplicationArguments(remote ? new String[]{"--source-db=isolated"} : new String[0]);
        var full = new DefaultApplicationArguments(remote ? new String[]{"--source-db=isolated","--full"} : new String[]{"--full"});
        origin.execute("INSERT INTO user_behavior(id,action) VALUES(2,'CLICK')");
        job.run(incremental);
        target.execute("CREATE VIEW live_events AS SELECT * FROM behavior_log; GRANT SELECT ON live_events TO PUBLIC");
        String dependencies = dependencies();
        origin.execute("INSERT INTO user_behavior(id) SELECT generate_series(4,1004)");
        try (var low = origin.getDataSource().getConnection(); var statement = low.createStatement()) {
            low.setAutoCommit(false);
            statement.execute("INSERT INTO user_behavior(id,action) VALUES(1,'PLAY')");
            duringCopy(() -> {
                try { low.commit(); } catch (java.sql.SQLException e) { throw new AssertionError(e); }
                jdbc(remote ? "source_store" : "target_store").execute("INSERT INTO user_behavior(id) VALUES(1005)");
            }).run(full);
        }
        assertTrue(target.queryForObject("""
                SELECT last_complete=3 AND repaired=1 AND copied=2 AND upper_id=1005
                FROM behavior_sync_checkpoint""", Boolean.class));
        assertEquals(dependencies, dependencies());
        var truth = origin.queryForList("SELECT * FROM user_behavior ORDER BY id");
        assertEquals(truth, target.queryForList("SELECT * FROM live_events ORDER BY id"));
        assertTrue(target.queryForObject("""
                SELECT previous_epoch=1 AND upper_id=1004 AND published_at IS NOT NULL
                    AND (new_summary::jsonb->>'count')::int=1002 AND (old_summary::jsonb->>'count')::int=1
                FROM behavior_rebuild""", Boolean.class));
        // 隔离回切演练只使用仍被源保留的旧行，单写者恢复前补入快照和切换后新提交。
        target.execute("""
                BEGIN;
                DELETE FROM behavior_log;
                INSERT INTO behavior_log SELECT id,user_id,item_id,action,value,scene,bucket,ts,position,exposure_id
                    FROM behavior_rebuild_row WHERE previous;
                COMMIT""");
        assertEquals(java.util.List.of(2L), ids());
        job.run(incremental);
        assertEquals(truth, target.queryForList("SELECT * FROM live_events ORDER BY id"));
    }

    private String dependencies() {
        return target.queryForObject("""
                SELECT concat('behavior_log'::regclass::oid, 'live_events'::regclass::oid,relacl,
                    'idx_behavior_log_user_action'::regclass::oid,'idx_behavior_log_item'::regclass::oid)
                FROM pg_class WHERE oid='live_events'::regclass""", String.class);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"disconnect","changed","deleted","tamper","stale","lock","write"})
    void failedPublicationNeverChangesExistingRows(String fault) throws Exception {
        source.execute("INSERT INTO user_behavior(id,action) VALUES(1,'CLICK')");
        job.run(new DefaultApplicationArguments("--source-db=isolated"));
        var full = new DefaultApplicationArguments("--source-db=isolated","--full");
        var before = target.queryForList("SELECT * FROM behavior_log");
        source.execute("INSERT INTO user_behavior(id) SELECT generate_series(2,1001)");
        try (var blocker = target.getDataSource().getConnection(); var stmt = blocker.createStatement()) {
            blocker.setAutoCommit(false);
            var failed = duringCopy(() -> {
                switch (fault) {
                    case "disconnect" -> assertEquals(1,sourceAdmin.queryForList("""
                            SELECT pg_terminate_backend(pid) FROM pg_stat_activity
                            WHERE application_name='sync-source_store' AND state='idle in transaction'""").size());
                    case "changed" -> jdbc("source_store").execute("UPDATE user_behavior SET value=1 WHERE id=1");
                    case "deleted" -> jdbc("source_store").execute("DELETE FROM user_behavior WHERE id=1");
                    case "tamper" -> target.execute("UPDATE behavior_rebuild_row SET scene='bad' WHERE id=2");
                    case "stale" -> target.execute("UPDATE behavior_sync_checkpoint SET lease_until=clock_timestamp()");
                    case "lock" -> {
                        try { stmt.execute("LOCK TABLE behavior_log IN ROW EXCLUSIVE MODE"); }
                        catch (java.sql.SQLException e) { throw new AssertionError(e); }
                    }
                    case "write" -> target.execute("ALTER TABLE behavior_log ADD CHECK(id<1001)");
                    default -> fail();
                }
            });
            RuntimeException failure = assertThrows(RuntimeException.class, () -> failed.run(full));
            if (fault.equals("lock")) assertTrue(failure.getMessage().contains("lock timeout"), failure::toString);
            if (fault.equals("write")) assertInstanceOf(DataIntegrityViolationException.class, failure);
            if (fault.equals("stale")) assertEquals(ErrorCode.JOB_ALREADY_RUNNING, ((PublicErrorException)failure).errorCode());
            if (java.util.Set.of("changed","deleted","tamper").contains(fault))
                assertEquals(ErrorCode.CONFLICT, assertInstanceOf(PublicErrorException.class, failure).errorCode());
            blocker.rollback();
        }
        assertEquals(before, target.queryForList("SELECT * FROM behavior_log"));
        assertEquals(0,target.queryForObject("SELECT count(*) FROM behavior_rebuild WHERE published_at IS NOT NULL",Integer.class));
        assertEquals(1,target.queryForObject("SELECT last_complete FROM behavior_sync_checkpoint",Integer.class));
    }

    @Test void schemaDriftAndReferencingForeignKeysRefuseReplacement() {
        target.execute("INSERT INTO user_behavior(id) VALUES(1)");
        job.run(new DefaultApplicationArguments());
        var full = new DefaultApplicationArguments("--full");
        target.execute("ALTER TABLE user_behavior ALTER COLUMN ts TYPE timestamptz");
        assertThrows(PublicErrorException.class, () -> job.run(full));
        target.execute("""
                ALTER TABLE user_behavior ALTER COLUMN ts TYPE timestamp;
                CREATE TABLE dependent_event(id bigint REFERENCES behavior_log ON DELETE CASCADE);
                COMMENT ON TABLE dependent_event IS '模拟依赖行为的读表';
                COMMENT ON COLUMN dependent_event.id IS '原行为主键';
                INSERT INTO dependent_event VALUES(1)""");
        assertThrows(PublicErrorException.class, () -> job.run(full));
        assertEquals(1,target.queryForObject("SELECT id FROM dependent_event", Integer.class));
        assertEquals(java.util.List.of(1L), ids());
    }

    @Test void unboundHistoryAndOversizedSnapshotsFailClosed() {
        target.execute("INSERT INTO user_behavior(id) VALUES(1)");
        job.run(new DefaultApplicationArguments());
        target.execute("DELETE FROM behavior_sync_checkpoint");
        var full = new DefaultApplicationArguments("--full");
        assertThrows(PublicErrorException.class, () -> job.run(full));
        job.run(new DefaultApplicationArguments());
        target.execute("INSERT INTO user_behavior(id) SELECT generate_series(2,100001)");
        assertThrows(PublicErrorException.class, () -> job.run(full));
        assertEquals(java.util.List.of(1L), ids());
        assertEquals(1,target.queryForObject("SELECT epoch FROM behavior_sync_checkpoint", Integer.class));
    }

    @Test void revisionDriftAndGapsBlockPublication() throws Exception {
        target.execute("INSERT INTO user_behavior(id) VALUES(1)");
        job.run(new DefaultApplicationArguments());
        var full = new DefaultApplicationArguments("--full");
        target.execute("""
                CREATE SCHEMA jobs_api_v1;
                CREATE VIEW jobs_api_v1.feature_revisions AS SELECT 'demo'::text AS scope, 1 AS source_revision, 'USER'::text AS entity;
                CREATE VIEW jobs_api_v1.feature_source_ready AS SELECT 'demo'::text AS scope, 0 AS delete_watermark""");
        try {
            assertThrows(PublicErrorException.class, () -> job.run(full));
            target.execute("CREATE OR REPLACE VIEW jobs_api_v1.feature_source_ready AS SELECT 'demo'::text AS scope, 1 AS delete_watermark");
            var drift = duringCopy(() -> target.execute("""
                    CREATE OR REPLACE VIEW jobs_api_v1.feature_revisions AS
                    SELECT 'demo'::text AS scope, 2 AS source_revision, 'USER'::text AS entity"""));
            assertThrows(PublicErrorException.class, () -> drift.run(full));
            assertEquals(java.util.List.of(1L), ids());
            assertEquals(1,target.queryForObject("SELECT last_complete FROM behavior_sync_checkpoint",Integer.class));
        } finally {
            target.execute("DROP SCHEMA jobs_api_v1 CASCADE");
        }
    }

    private java.util.List<Long> ids() {
        return target.queryForList("SELECT id FROM behavior_log ORDER BY id", Long.class);
    }

    @Test void legacyRowsAndDefaultPageBudgetResumeFromSavedCursor() {
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                new org.springframework.core.io.ClassPathResource("db/bootstrap/behavior-log.sql")).execute(target.getDataSource());
        target.execute("""
                INSERT INTO user_behavior(id) SELECT generate_series(1,100001);
                INSERT INTO behavior_log(id) VALUES(100001);
                ANALYZE user_behavior""");
        var plan = target.queryForList("""
                EXPLAIN SELECT * FROM user_behavior WHERE id>99000 AND id<=100001 ORDER BY id LIMIT 1000""", String.class);
        assertTrue(plan.stream().anyMatch(line -> line.contains("user_behavior_pkey")), plan::toString);
        job.run(new DefaultApplicationArguments());
        assertTrue(target.queryForObject("""
                SELECT state='RUNNING' AND lease_until IS NULL AND pages=100 AND cursor_id=100000
                    AND repaired=100000 AND last_complete=0 FROM behavior_sync_checkpoint""", Boolean.class));
        String run = target.queryForObject("SELECT run_id::text FROM behavior_sync_checkpoint", String.class);
        job.run(new DefaultApplicationArguments());
        assertEquals(run, target.queryForObject("SELECT run_id::text FROM behavior_sync_checkpoint", String.class));
        assertTrue(target.queryForObject("""
                SELECT state='COMPLETE' AND last_complete=1 AND attempt=2 AND pages=101 AND scanned=100001
                    AND copied=100000 FROM behavior_sync_checkpoint""", Boolean.class));
        assertEquals(100001, count());
    }

    @Test void expiredWriterCannotCopyOrAdvanceAfterTakeover() throws Exception {
        target.execute("INSERT INTO user_behavior(id) SELECT generate_series(1,2001)");
        var sessions = new SqlSessionTemplate(SpringSqlSessions.create(target.getDataSource(),
                "classpath*:mapper/offline/primary/**/*.xml"));
        var args = new DefaultApplicationArguments();
        var stale = new SyncBehaviorLogJob(sessions) {
            @Override void afterPageCommitted(com.recsys.offline.persistence.mapper.primary.BehaviorLogMapper.Checkpoint c) {
                assertEquals(1000, count());
                assertEquals(ErrorCode.JOB_ALREADY_RUNNING,
                        assertThrows(PublicErrorException.class, () -> job.run(args)).errorCode());
                target.execute("UPDATE behavior_sync_checkpoint SET lease_until=clock_timestamp()-interval '1 second'");
                target.execute("INSERT INTO user_behavior(id) VALUES(2002)");
                job.run(new DefaultApplicationArguments("--max-pages=1"));
                assertEquals(2000, count());
            }
        };
        assertEquals(ErrorCode.JOB_ALREADY_RUNNING, assertThrows(PublicErrorException.class, () -> stale.run(args)).errorCode());
        assertEquals(2000, count());
        job.run(args);
        assertEquals(2001, count());
        assertTrue(target.queryForObject("""
                SELECT last_complete=1 AND pages=3 AND attempt=3 AND upper_id=2001 AND copied=2001
                FROM behavior_sync_checkpoint""", Boolean.class));
        job.run(args);
        assertEquals(2002, count());
        assertTrue(target.queryForObject("SELECT last_complete=2 AND copied=1 FROM behavior_sync_checkpoint", Boolean.class));
    }

    @Test void crashedWriterResumesAtCommittedPageWithoutRewritingIt() throws Exception {
        target.execute("INSERT INTO user_behavior(id) SELECT generate_series(1,2000)");
        var sessions = new SqlSessionTemplate(SpringSqlSessions.create(target.getDataSource(),
                "classpath*:mapper/offline/primary/**/*.xml"));
        var crashed = new SyncBehaviorLogJob(sessions) {
            @Override void afterPageCommitted(com.recsys.offline.persistence.mapper.primary.BehaviorLogMapper.Checkpoint c) {
                throw new SimulatedExit();
            }
        };
        var args = new DefaultApplicationArguments();
        assertThrows(SimulatedExit.class, () -> crashed.run(args));
        assertEquals(1000, count());
        target.execute("UPDATE behavior_sync_checkpoint SET lease_until=clock_timestamp()-interval '1 second'");
        job.run(args);
        assertTrue(target.queryForObject("""
                SELECT state='COMPLETE' AND pages=2 AND scanned=2000 AND copied=2000 AND attempt=2
                FROM behavior_sync_checkpoint""", Boolean.class));
    }

    private static final class SimulatedExit extends Error { }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void conflictPausesWithoutWritingOtherRowsOrChangingBinding(boolean remote) {
        var db = remote ? source : target;
        String[] options = remote ? new String[]{"--source-db=isolated"} : new String[0];
        var args = new DefaultApplicationArguments(options);
        db.execute("INSERT INTO user_behavior(id,action) VALUES(1,'CLICK')");
        job.run(args);
        assertThrows(PublicErrorException.class, () -> job.run(new DefaultApplicationArguments("--source-id=another","--full")));
        db.execute("UPDATE user_behavior SET position=0; INSERT INTO user_behavior(id) VALUES(2)");
        assertEquals(ErrorCode.CONFLICT, assertThrows(PublicErrorException.class, () -> job.run(args)).errorCode());
        assertTrue(target.queryForObject("""
                SELECT state='PAUSED' AND conflict_id=1 AND cursor_id=0 AND last_complete=1
                FROM behavior_sync_checkpoint""", Boolean.class));
        assertThrows(PublicErrorException.class, () -> job.run(args));
        assertEquals(1, count());
        assertNull(target.queryForObject("SELECT position FROM behavior_log", Integer.class));
    }

    @Test void physicalSourceChangeOrMissingRowNeverDeletesTarget() {
        target.execute("INSERT INTO user_behavior(id) VALUES(1)");
        job.run(new DefaultApplicationArguments());
        target.execute("DELETE FROM user_behavior");
        job.run(new DefaultApplicationArguments());
        assertEquals(1, count());
        target.execute("""
                ALTER TABLE user_behavior RENAME TO original;
                CREATE TABLE user_behavior (LIKE original INCLUDING ALL);
                INSERT INTO user_behavior(id) VALUES(2)""");
        assertEquals(ErrorCode.CONFLICT, assertThrows(PublicErrorException.class,
                () -> job.run(new DefaultApplicationArguments("--full"))).errorCode());
        assertEquals(1, count());
    }

    @Test void sameDatabaseIncrementalReplayAndExplicitFullReload() {
        target.execute("INSERT INTO user_behavior VALUES(1,NULL,NULL,'CLICK',NULL,NULL,NULL,'2024-01-01 00:00:00.123456',NULL,NULL),(3,3,30,'RATING',4,'s','b',NULL,0,'exposure')");
        job.run(new DefaultApplicationArguments());
        job.run(new DefaultApplicationArguments());
        assertEquals(2, count());
        assertEquals("2024-01-01 00:00:00.123456", target.queryForObject("SELECT ts::text FROM behavior_log WHERE id=1", String.class));
        assertNull(target.queryForObject("SELECT value FROM behavior_log WHERE id=1", Double.class));
        target.execute("UPDATE user_behavior SET action='LIKE' WHERE id=1; INSERT INTO user_behavior(id,action) VALUES(2,'PLAY')");
        assertEquals(2, count());
        assertEquals("CLICK", target.queryForObject("SELECT action FROM behavior_log WHERE id=1", String.class));
        job.run(new DefaultApplicationArguments("--full"));
        assertEquals(3, count());
        assertEquals("LIKE", target.queryForObject("SELECT action FROM behavior_log WHERE id=1", String.class));
    }

    @Test void remoteSelectOnlyRoleCanReadWithoutClusterControlPrivilege() throws Exception {
        source.execute("""
                CREATE ROLE behavior_reader LOGIN PASSWORD 'isolated';
                GRANT USAGE ON SCHEMA source_store TO behavior_reader;
                GRANT SELECT ON user_behavior TO behavior_reader;
                INSERT INTO user_behavior(id,ts) VALUES(1,'2026-01-01 00:00:00.123456')""");
        var reader = new DriverManagerDataSource(REMOTE.getJdbcUrl() + (REMOTE.getJdbcUrl().contains("?") ? "&" : "?") + "currentSchema=source_store",
                "behavior_reader", "isolated");
        var sessions = new SqlSessionTemplate(SpringSqlSessions.create(reader,
                "classpath*:mapper/offline/source/BehaviorCopySourceMapper.xml"));
        var writer = new SqlSessionTemplate(SpringSqlSessions.create(target.getDataSource(),
                "classpath*:mapper/offline/primary/**/*.xml"));
        var restricted = new SyncBehaviorLogJob(writer) {
            @Override SqlSessionTemplate buildSourceSessions(String name) { return sessions; }
        };
        restricted.run(new DefaultApplicationArguments("--source-db=isolated"));
        restricted.run(new DefaultApplicationArguments("--source-db=isolated","--full"));
        source.execute("REVOKE SELECT ON user_behavior FROM behavior_reader");
        assertThrows(org.springframework.dao.DataAccessException.class, () ->
                restricted.run(new DefaultApplicationArguments("--source-db=isolated","--full")));
        assertEquals("2026-01-01 00:00:00.123456", target.queryForObject("SELECT ts::text FROM behavior_log", String.class));
    }

    @Test void crossDatabaseCopiesNullableColumnsAndClosesSourceConnection() {
        source.execute("INSERT INTO user_behavior(id,action,ts) SELECT n,'CLICK','2024-01-01 00:00:00.123456'::timestamp FROM generate_series(1,1002) n");
        job.run(new DefaultApplicationArguments("--source-db=isolated"));
        job.run(new DefaultApplicationArguments("--source-db=isolated"));
        assertEquals(1002, count());
        assertEquals(0, target.queryForObject("SELECT count(*) FROM user_behavior", Integer.class));
        assertEquals(1002, target.queryForObject("SELECT count(*) FROM behavior_log WHERE user_id IS NULL AND item_id IS NULL AND value IS NULL AND position IS NULL AND exposure_id IS NULL AND ts='2024-01-01 00:00:00.123456'", Integer.class));
        assertEquals(0, sourceAdmin.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE application_name='sync-source_store'", Integer.class));
    }

    @Test void crossDatabaseSecondBatchFailureKeepsOnlyCommittedFirstBatch() {
        var args = new DefaultApplicationArguments("--source-db=isolated");
        job.run(args);
        target.execute("ALTER TABLE behavior_log ADD CHECK(value >= 0)");
        source.execute("INSERT INTO user_behavior(id,value) SELECT n,CASE WHEN n=1002 THEN -1 ELSE 1 END FROM generate_series(1,1002) n");
        assertThrows(DataIntegrityViolationException.class, () -> job.run(new DefaultApplicationArguments("--source-db=isolated")));
        assertEquals(1000, count());
        assertEquals(0, target.queryForObject("SELECT count(*) FROM behavior_log WHERE id IN(1001,1002)", Integer.class));
        assertEquals(1000, target.queryForObject("SELECT cursor_id FROM behavior_sync_checkpoint", Integer.class));
        source.execute("UPDATE user_behavior SET value=1 WHERE id=1002");
        job.run(args);
        assertEquals(1002, count());
        assertTrue(target.queryForObject("SELECT attempt=2 AND scanned=1002 AND pages=2 FROM behavior_sync_checkpoint", Boolean.class));
        assertEquals(0, sourceAdmin.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE application_name='sync-source_store'", Integer.class));
    }

    @Test void outerTransactionCanRollBackFullReloadAndCopiedRows() {
        target.execute("INSERT INTO user_behavior(id,action) VALUES(1,'CLICK')");
        job.run(new DefaultApplicationArguments());
        target.execute("UPDATE user_behavior SET action='LIKE'; INSERT INTO user_behavior(id,action) VALUES(2,'PLAY')");
        new TransactionTemplate(new DataSourceTransactionManager(target.getDataSource())).executeWithoutResult(status -> {
            job.run(new DefaultApplicationArguments("--full"));
            assertEquals(2, count());
            status.setRollbackOnly();
        });
        assertEquals(1, count());
        assertEquals("CLICK", target.queryForObject("SELECT action FROM behavior_log WHERE id=1", String.class));
    }

    @Test void bootstrapUpgradesLegacyExposureColumnAndKeepsBothIndexes() {
        job.run(new DefaultApplicationArguments());
        target.execute("ALTER TABLE behavior_log DROP COLUMN exposure_id");
        target.execute("INSERT INTO user_behavior(id,exposure_id) VALUES(1,'legacy-upgrade')");
        job.run(new DefaultApplicationArguments());
        assertEquals(10, target.queryForObject("SELECT count(*) FROM pg_attribute WHERE attrelid='behavior_log'::regclass AND attnum>0 AND NOT attisdropped AND col_description(attrelid,attnum) IS NOT NULL", Integer.class));
        assertEquals("legacy-upgrade", target.queryForObject("SELECT exposure_id FROM behavior_log WHERE id=1", String.class));
        assertEquals(2, target.queryForObject("SELECT count(*) FROM pg_indexes WHERE schemaname='target_store' AND indexname IN('idx_behavior_log_user_action','idx_behavior_log_item')", Integer.class));
    }

    @Test void invalidSourceOptionCannotCreateOrClearReadModelEvenWithFull() {
        for (String[] options : new String[][]{{"--full", "--source-db"}, {"--full", "--source-db= "},
                {"--full", "--source-db=one", "--source-db=two"}}) {
            assertEquals(ErrorCode.JOB_INVALID_ARGUMENT, assertThrows(PublicErrorException.class,
                    () -> job.run(new DefaultApplicationArguments(options))).errorCode());
            assertNull(target.queryForObject("SELECT to_regclass('behavior_log')::text", String.class));
        }
        target.execute("INSERT INTO user_behavior(id) VALUES(1)");
        job.run(new DefaultApplicationArguments());
        var original = target.queryForList("SELECT * FROM behavior_log");
        target.execute("INSERT INTO user_behavior(id) VALUES(2)");
        for (String[] options : new String[][]{{"--full", "--source-db"}, {"--full", "--source-db= "},
                {"--full", "--source-db=one", "--source-db=two"}}) {
            assertEquals(ErrorCode.JOB_INVALID_ARGUMENT, assertThrows(PublicErrorException.class,
                    () -> job.run(new DefaultApplicationArguments(options))).errorCode());
            assertEquals(original, target.queryForList("SELECT * FROM behavior_log"));
        }
        job.run(new DefaultApplicationArguments("--full"));assertEquals(2, count());
    }

    private JdbcTemplate jdbc(String schema) {
        var pg = schema.equals("source_store") ? REMOTE : PG;
        String url = pg.getJdbcUrl() + (pg.getJdbcUrl().contains("?") ? "&" : "?")
                + "currentSchema=" + schema + "&ApplicationName=sync-" + schema;
        return new JdbcTemplate(new DriverManagerDataSource(url, pg.getUsername(), pg.getPassword()));
    }

    private int count() {
        return target.queryForObject("SELECT count(*) FROM behavior_log", Integer.class);
    }
}
