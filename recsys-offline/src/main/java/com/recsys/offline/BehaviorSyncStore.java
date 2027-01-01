package com.recsys.offline;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.persistence.mapper.primary.BehaviorLogMapper;
import com.recsys.offline.persistence.mapper.primary.BehaviorLogMapper.Checkpoint;
import com.recsys.offline.persistence.mapper.source.BehaviorCopySourceMapper.Snapshot;
import com.recsys.offline.persistence.model.BehaviorLogRow;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.util.List;
import java.util.UUID;

/** 仅管理目标库的行为扫描租约与页事务。源库快照不参与目标提交。 */
final class BehaviorSyncStore {
    private final BehaviorLogMapper mapper;
    private final DataSource target;
    private final TransactionTemplate tx;

    BehaviorSyncStore(SqlSessionTemplate sessions) {
        mapper = sessions.getMapper(BehaviorLogMapper.class);
        target = sessions.getConfiguration().getEnvironment().getDataSource();
        tx = new TransactionTemplate(new DataSourceTransactionManager(target));
        tx.setTimeout(15);
    }

    /** 首次启动同一把锁串行安装，已就绪的读表无需重复排它 DDL。 */
    Checkpoint claim(String source, Snapshot snapshot) {
        return tx.execute(status -> acquire(source, snapshot, false));
    }

    private Checkpoint acquire(String source, Snapshot snapshot, boolean full) {
        mapper.budget();
        mapper.lock();
        if (!mapper.ready()) install("db/bootstrap/behavior-log.sql");
        install("db/behavior-sync/V001__behavior_sync.sql");
        if (full) {
            install("db/behavior-sync/V002__behavior_rebuild.sql");
            check(mapper.eligible());
        }
        if (mapper.claim(source, snapshot.fingerprint(), UUID.randomUUID().toString(), snapshot.upperId(), full) != 1) {
            var current = mapper.checkpoint();
            if (!source.equals(current.sourceId()) || !snapshot.fingerprint().equals(current.sourceFingerprint())
                    || current.conflictId() != null) throw new PublicErrorException(ErrorCode.CONFLICT);
            throw new PublicErrorException(ErrorCode.JOB_ALREADY_RUNNING);
        }
        return mapper.checkpoint();
    }

    private void install(String resource) {
        new ResourceDatabasePopulator(new ClassPathResource(resource)).execute(target);
    }

    /** 每个版本关联一份只读快照。未发布时检查点仍从零开始，增量接管不会跳过暂存行。 */
    record Build(Checkpoint claim, String expected, String old, String marks) { }

    Build begin(String source, Snapshot snapshot, String snapshotId, String expected) {
        return tx.execute(status -> {
            var c = acquire(source, snapshot, true);
            var old = mapper.summary(null, false);
            var marks = watermarks();
            check(marks != null && mapper.beginBuild(c, snapshotId, old, expected, marks) == 1);
            return new Build(c, expected, old, marks);
        });
    }

    private String watermarks() {
        return mapper.hasRevisions() ? mapper.watermarks() : "UNCONFIGURED";
    }

    /** 暂存按页单独提交，租约过期或被接管后不再接受旧执行者的写入。 */
    void stage(Checkpoint c, long after, List<BehaviorLogRow> page) {
        tx.executeWithoutResult(status -> {
            fence(c);
            check(mapper.stage(c, page) == page.size());
            // 主键严格有序，整页等值同时覆盖双向缺号、空字段和同号异义。
            check(page.equals(mapper.staged(c.runId(), after)));
            check(mapper.renew(c) == 1);
        });
    }

    List<BehaviorLogRow> staged(Checkpoint c, long after) {
        return tx.execute(status -> {
            fence(c);
            check(mapper.renew(c) == 1);
            return mapper.staged(c.runId(), after);
        });
    }

    /** 原表行、旧读本和检查点共享提交边界，所有失败均由目标事务撤回。 */
    void publish(Build build, long rows) {
        tx.executeWithoutResult(status -> {
            var c = build.claim();
            String run = c.runId();
            mapper.budget();
            fence(c);
            mapper.lockPublication();
            check(mapper.eligible() && build.marks().equals(watermarks()));
            check(build.expected().equals(mapper.summary(run, false)));
            int saved = mapper.backup(run);
            check(build.old().equals(mapper.summary(run, true)));
            check(mapper.removeOld() == saved && mapper.publish(run) == rows);
            check(build.expected().equals(mapper.summary(null, false)));
            check(mapper.seal(run, build.old(), build.expected(), build.marks()) == 1);
            var page = new BehaviorLogMapper.Page(rows, rows, 0, c.upperId(), null);
            check(mapper.advance(c, page, true) == 1);
        });
    }

    private void fence(Checkpoint c) {
        if (!mapper.owns(c)) throw new PublicErrorException(ErrorCode.JOB_ALREADY_RUNNING);
    }

    private static void check(boolean valid) {
        if (!valid) throw new PublicErrorException(ErrorCode.CONFLICT);
    }

    /** 本地来源也在页事务内验证。冲突页整页零新增，先提交暂停状态再向调用者报告。 */
    Checkpoint commit(Checkpoint claim, List<BehaviorLogRow> rows, Runnable verifyLocal) {
        return tx.execute(status -> {
            fence(claim);
            verifyLocal.run();
            var page = mapper.copyPage(claim, rows);
            boolean complete = page.lastId() == null || page.lastId() == claim.upperId();
            if (mapper.advance(claim, page, complete) != 1) throw new PublicErrorException(ErrorCode.JOB_ALREADY_RUNNING);
            return mapper.checkpoint();
        });
    }

    /** 中途失败或页预算用尽时交还剩余工作。旧租约无法释放新执行者。 */
    void release(Checkpoint claim) {
        if (mapper.release(claim) != 1) throw new PublicErrorException(ErrorCode.JOB_LOCK_RELEASE_FAILED);
    }
}
