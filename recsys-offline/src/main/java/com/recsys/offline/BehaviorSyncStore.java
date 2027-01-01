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

/** 仅管理目标库的行为扫描租约与页事务。源库读完一页即释放，不参与目标提交。 */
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

    /** 历史 full 保持外部事务回滚语义。独立暂存和发布由后续重建入口负责。 */
    void full(Runnable reload) {
        var full = new TransactionTemplate(tx.getTransactionManager());
        full.executeWithoutResult(status -> reload.run());
    }

    /** 首次启动同一把锁串行安装，只有同一来源可以领取既有进度。 */
    Checkpoint claim(String source, Snapshot snapshot, boolean full) {
        return tx.execute(status -> {
            mapper.lock();
            new ResourceDatabasePopulator(new ClassPathResource("db/bootstrap/behavior-log.sql"),
                    new ClassPathResource("db/behavior-sync/V001__behavior_sync.sql")).execute(target);
            if (mapper.claim(source, snapshot.fingerprint(), UUID.randomUUID().toString(), snapshot.upperId(), full) != 1) {
                var current = mapper.checkpoint();
                if (!source.equals(current.sourceId()) || !snapshot.fingerprint().equals(current.sourceFingerprint())
                        || current.conflictId() != null) throw new PublicErrorException(ErrorCode.CONFLICT);
                throw new PublicErrorException(ErrorCode.JOB_ALREADY_RUNNING);
            }
            if (full) mapper.truncate();
            return mapper.checkpoint();
        });
    }

    /** 本地来源也在页事务内验证。冲突页整页零新增，先提交暂停状态再向调用者报告。 */
    Checkpoint commit(Checkpoint claim, List<BehaviorLogRow> rows, Runnable verifyLocal) {
        return tx.execute(status -> {
            if (!mapper.owns(claim)) throw new PublicErrorException(ErrorCode.JOB_ALREADY_RUNNING);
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
