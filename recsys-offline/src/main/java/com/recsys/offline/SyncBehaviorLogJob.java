package com.recsys.offline;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.persistence.OfflineSourceSessions;
import com.recsys.offline.persistence.mapper.primary.BehaviorLogMapper.Checkpoint;
import com.recsys.offline.persistence.mapper.source.BehaviorCopySourceMapper;
import com.recsys.offline.persistence.mapper.source.BehaviorCopySourceMapper.Snapshot;
import com.recsys.persistence.spring.SpringSqlSessions;
import org.mybatis.spring.SqlSessionTemplate;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.ApplicationArguments;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;

/**
 * 对追加且保留至下一完整轮的正序号行为做有界核对，不承诺捕获已从源移除的记录。
 * 本库和 --source-db 分别以 local 和 db:库名绑定，可用 --source-id 指定稳定逻辑来源。
 * 历史导入只能作为同一 user_behavior 的一部分，独立历史来源须使用独立目标。
 * 集群控制信息不可读时使用地址和端口核验，路由变更须复核。物理克隆需分配不同逻辑标识。
 * 源仅需 SELECT，目标需建表、写入和检查点权限，显式 --full 另需 TRUNCATE。
 */
@Component
public class SyncBehaviorLogJob implements OfflineJob {
    private static final String SOURCE = "classpath*:mapper/offline/source/BehaviorCopySourceMapper.xml";
    private static final int MAX_PAGES = 100;
    private final DataSource target;
    private final BehaviorSyncStore store;

    /** 复用主源连接，保证同库读写与检查点共享事务。 */
    public SyncBehaviorLogJob(@Qualifier("sqlSessionTemplate") SqlSessionTemplate sessions) {
        target = sessions.getConfiguration().getEnvironment().getDataSource();
        store = new BehaviorSyncStore(sessions);
    }

    /** 保留旧调度名称。 */
    @Override public String name() { return "sync-behavior-log"; }

    /** 参数与物理来源先于目标变更验证。普通补扫必须拥有独立页提交边界。 */
    @Override public void run(ApplicationArguments args) {
        String db = JobArguments.text(args, "source-db", null);
        String sourceId = JobArguments.text(args, "source-id", db == null ? "local" : "db:" + db);
        boolean full = args.containsOption("full");
        int pages = JobArguments.integer(args, "max-pages", MAX_PAGES);
        if (db != null && !db.matches("[A-Za-z0-9_][A-Za-z0-9_-]{0,62}")
                || !sourceId.matches("[A-Za-z0-9_:.-]{1,128}") || pages < 1 || pages > MAX_PAGES
                || full && (!args.getOptionValues("full").isEmpty() || args.containsOption("max-pages"))
                || !full && TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
        }
        var sessions = db == null ? localSessions() : buildSourceSessions(db);
        var source = sessions.getMapper(BehaviorCopySourceMapper.class);
        var read = new TransactionTemplate(new DataSourceTransactionManager(
                sessions.getConfiguration().getEnvironment().getDataSource()));
        read.setReadOnly(true);
        read.setTimeout(10);
        Snapshot snapshot = source.snapshot();
        if (snapshot.invalid()) throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
        if (full) store.full(() -> scan(sourceId, snapshot, source, db == null ? null : read, Integer.MAX_VALUE, true));
        else scan(sourceId, snapshot, source, db == null ? null : read, pages, false);
    }

    private void scan(String id, Snapshot snapshot, BehaviorCopySourceMapper source,
                      TransactionTemplate remote, int pages, boolean full) {
        Checkpoint current = store.claim(id, snapshot, full);
        try {
            for (int n = 0; n < pages; n++) {
                var claim = current;
                // 异库身份校验和分页在同一个只读连接内，目标事务开启前释放。
                var rows = remote == null ? null : remote.execute(status -> {
                    verify(source, claim);
                    return source.page(claim.cursorId(), claim.upperId());
                });
                current = store.commit(claim, rows, () -> {
                    if (remote == null) verify(source, claim);
                });
                if (!"RUNNING".equals(current.state())) break;
                afterPageCommitted(current);
            }
        } catch (RuntimeException failure) {
            try { store.release(current); }
            catch (RuntimeException unavailable) { failure.addSuppressed(unavailable); }
            throw failure;
        }
        if ("RUNNING".equals(current.state())) store.release(current);
        LoggerFactory.getLogger(getClass()).info(
                "sync-behavior-log run={} owner={} epoch={} state={} cursor={} upper={} pages={} scanned={} copied={} repaired={} conflict={} resumes={} lastComplete={} elapsedMs={} continuationRequired={}",
                current.runId(), current.owner(), current.epoch(), current.state(), current.cursorId(), current.upperId(), current.pages(),
                current.scanned(), current.copied(), current.repaired(), current.conflictId(), current.attempt()-1,
                current.lastComplete(), current.elapsedMs(), "RUNNING".equals(current.state()));
        if (current.conflictId() != null) throw new PublicErrorException(ErrorCode.CONFLICT);
    }

    private static void verify(BehaviorCopySourceMapper source, Checkpoint claim) {
        var actual = source.snapshot();
        if (actual.invalid() || !actual.fingerprint().equals(claim.sourceFingerprint()))
            throw new PublicErrorException(ErrorCode.CONFLICT);
    }

    /** 隔离测试可在已提交页后模拟执行者失联。 */
    void afterPageCommitted(Checkpoint checkpoint) { }

    private SqlSessionTemplate localSessions() {
        try { return new SqlSessionTemplate(SpringSqlSessions.create(target, SOURCE)); }
        catch (Exception invalid) { throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT, invalid); }
    }

    /** 独立库连接限时，测试使用独占容器替代。 */
    SqlSessionTemplate buildSourceSessions(String sourceDb) {
        return OfflineSourceSessions.createBounded(sourceDb, SOURCE);
    }
}
