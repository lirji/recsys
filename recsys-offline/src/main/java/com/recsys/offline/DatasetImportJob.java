package com.recsys.offline;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.persistence.mapper.dataset.DatasetMapper;
import com.recsys.offline.persistence.mapper.dataset.DatasetMapper.Header;
import com.recsys.persistence.spring.SpringSqlSessions;
import org.mybatis.spring.SqlSessionTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;

/** 显式独立启动的 MovieLens small 版本导入器，不注册到一般作业扫描和 DAG。 */
public final class DatasetImportJob implements OfflineJob {
    static final String NAME = "dataset-import";
    private static final Logger LOG = LoggerFactory.getLogger(DatasetImportJob.class);
    private static final int BATCH = 1000;
    private final DatasetPreflightJob preflight;
    private final DatasetMapper mapper;
    private final TransactionTemplate tx;

    /** 仅接受训练库专用连接，账号应只具有 training_v1 内的最小读写权限。 */
    public DatasetImportJob(DatasetPreflightJob preflight,
            @Value("${DATASET_JDBC_URL:}") String url, @Value("${DATASET_DB_USER:}") String user,
            @Value("${DATASET_DB_PASSWORD:}") String password) throws Exception {
        if (!url.startsWith("jdbc:postgresql://") || user.isBlank() || password.isBlank()) {
            throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
        }
        this.preflight = preflight;
        DataSource source = new DriverManagerDataSource(url, user, password);
        mapper = new SqlSessionTemplate(SpringSqlSessions.create(source,
                "classpath*:mapper/offline/dataset/*.xml")).getMapper(DatasetMapper.class);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        tx.setTimeout(120);
    }

    @Override
    public String name() {
        return NAME;
    }

    /** 输入摘要由预检提供，截点或任一文件改变都必须重新确认版本。 */
    @Override
    public void run(ApplicationArguments args) throws Exception {
        long cutoff = DatasetPreflightJob.cutoff(args);
        String id = JobArguments.text(args, "dataset-id", "");
        if (!id.matches("[0-9a-f]{64}")) throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
        var snapshot = preflight.snapshot(cutoff);
        if (!id.equals(snapshot.summary().digest())) throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID);
        var header = new Header(id, cutoff, snapshot.movies().size(), snapshot.ratings().size());
        tx.executeWithoutResult(status -> mapper.create(header));
        // 中断只在完整批次间生效。任一事务返回未知时停止，重跑原摘要再查进度。
        while (!Thread.currentThread().isInterrupted()) {
            if (Boolean.TRUE.equals(tx.execute(status -> step(header, snapshot)))) {
                LOG.info("训练版本已发布，摘要={} 影片={} 评分={}", id, header.movieCount(), header.ratingCount());
                return;
            }
        }
        throw new InterruptedException();
    }

    /** 锁内重新读取进度，允许多个同版本执行者安全接续。行和检查点必须同生同灭。 */
    private boolean step(Header header, DatasetPreflightJob.Snapshot data) {
        var progress = mapper.lock(header);
        require(progress != null);
        if (progress.published()) return true;
        int before = progress.committed();
        int offset = before - header.movieCount();
        String id = header.datasetId();
        int count;
        if (offset < 0) {
            count = Math.min(BATCH, -offset);
            require(mapper.movies(id, data.movies().subList(before, before + count)) == count);
        } else if (offset < header.ratingCount()) {
            count = Math.min(BATCH, header.ratingCount() - offset);
            require(mapper.ratings(id, data.ratings().subList(offset, offset + count)) == count);
        } else {
            // 恢复时不能仅凭行数发布。逐页核对既有暂存行，连同最终切换共用版本锁。
            for (int i = 0; i < header.movieCount(); i += BATCH) {
                require(data.movies().subList(i, Math.min(i + BATCH, header.movieCount()))
                        .equals(mapper.readMovies(id, i, BATCH)));
            }
            for (int i = 0; i < header.ratingCount(); i += BATCH) {
                require(data.ratings().subList(i, Math.min(i + BATCH, header.ratingCount()))
                        .equals(mapper.readRatings(id, i, BATCH)));
            }
            require(mapper.publish(id) == 1);
            return true;
        }
        require(mapper.advance(id, before, before + count) == 1);
        return false;
    }

    private static void require(boolean valid) {
        if (!valid) throw new PublicErrorException(ErrorCode.JOB_STATUS_INVALID);
    }
}
