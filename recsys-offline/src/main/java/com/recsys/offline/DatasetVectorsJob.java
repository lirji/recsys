package com.recsys.offline;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.embedding.EmbeddingProperties;
import com.recsys.embedding.LocalBgeEmbeddingClient;
import com.recsys.offline.persistence.mapper.dataset.DatasetVectorMapper;
import com.recsys.persistence.spring.SpringSqlSessions;
import org.mybatis.spring.SqlSessionTemplate;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import com.recsys.common.embedding.VectorRevision;
import java.util.Arrays;
import java.util.ArrayList;

/** 在独立的训练库内按预算续建版本化向量，绝不调用外部模型或覆盖旧向量表。 */
@EnableConfigurationProperties(EmbeddingProperties.class)
public final class DatasetVectorsJob implements OfflineJob {
    static final String NAME = "dataset-vectors";
    private final DatasetVectorMapper mapper;
    private final TransactionTemplate tx;
    private final LocalBgeEmbeddingClient client;

    /** 只加载本地客户端，未配置明确的训练库时拒绝执行。 */
    public DatasetVectorsJob(@Value("${DATASET_JDBC_URL:}") String url, @Value("${DATASET_DB_USER:}") String user,
                             @Value("${DATASET_DB_PASSWORD:}") String password,
                             LocalBgeEmbeddingClient client, EmbeddingProperties props) throws Exception {
        if (!url.startsWith("jdbc:postgresql://") || user.isBlank() || password.isBlank()
                || !client.isReady() || client.dimension() != 768 || !props.getLocal().getQueryInstruction().isEmpty()) {
            throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
        }
        var source = new DriverManagerDataSource(url, user, password);
        mapper = new SqlSessionTemplate(SpringSqlSessions.create(source,
                "classpath*:mapper/offline/dataset/*.xml")).getMapper(DatasetVectorMapper.class);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        this.client = client;
    }

    @Override public String name() { return NAME; }

    /** 本次配额耗尽只保留已完成的物品。完整性核对与画像生成、发布在同一事务内完成。 */
    @Override public void run(ApplicationArguments args) throws Exception {
        String dataset = JobArguments.text(args, "dataset-id", "");
        String scope = JobArguments.text(args, "scope", "");
        long cutoff = DatasetPreflightJob.cutoff(args);
        int budget = JobArguments.integer(args, "item-budget", 100);
        if (!dataset.matches("[a-f0-9]{64}") || !scope.matches("[a-zA-Z0-9_-]{1,48}")
                || budget < 1 || budget > 100000) throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
        String version = VectorRevision.of(scope, dataset, cutoff, client).version();
        mapper.start(new DatasetVectorMapper.Release(version, dataset, scope, cutoff));
        if (mapper.counts(version) == null) throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
        while (budget > 0) {
            var page = mapper.missing(version, Math.min(100, budget));
            if (page.isEmpty()) break;
            // 推理在数据库事务外完成。一次写入一页，避免每部影片新建 JDBC 连接。
            var rows = new ArrayList<DatasetVectorMapper.Input>(page.size());
            for (var movie : page) {
                var vector = client.embedText(movie.title().strip() + " " + movie.genres().replace('|', ' '));
                double norm = 0;
                for (float value : vector) norm += value * value;
                if (vector.length != 768 || !Double.isFinite(norm) || norm <= 0) {
                    throw new PublicErrorException(ErrorCode.JOB_EXECUTION_FAILED);
                }
                rows.add(new DatasetVectorMapper.Input(movie.itemId(), Arrays.toString(vector)));
            }
            int inserted = mapper.append(version, rows);
            // 并行续跑者可能先写完同一页。零新增时必须确认缺口已经前移。
            if (inserted == 0 && mapper.missing(version, 1).equals(page.subList(0, 1))) {
                throw new PublicErrorException(ErrorCode.JOB_EXECUTION_FAILED);
            }
            budget -= page.size();
        }
        finish(mapper, tx, version);
    }

    /** 两种编码空间均在本地按同一正反馈规则构建用户画像并校验完整性。 */
    static void finish(DatasetVectorMapper mapper, TransactionTemplate tx, String version) {
        var result = tx.execute(status -> {
            var counts = mapper.counts(version);
            if (counts.published() || counts.items() < counts.movies()) return counts;
            if (counts.items() > counts.movies()) throw new PublicErrorException(ErrorCode.JOB_EXECUTION_FAILED);
            if (counts.eligible() == 0) throw new PublicErrorException(ErrorCode.JOB_NO_BEHAVIOR);
            mapper.profiles(version);
            var ready = mapper.counts(version);
            if (ready.users() != ready.eligible()) throw new PublicErrorException(ErrorCode.JOB_EXECUTION_FAILED);
            mapper.publish(version);
            // 并行续跑者可能已发布。仅在确认发布可见后提交本次画像，否则整体回滚。
            var verified = mapper.counts(version);
            if (!verified.published()) throw new PublicErrorException(ErrorCode.JOB_EXECUTION_FAILED);
            return verified;
        });
        LoggerFactory.getLogger(DatasetVectorsJob.class).info("向量版本={} 覆盖={}", version, result);
    }
}
