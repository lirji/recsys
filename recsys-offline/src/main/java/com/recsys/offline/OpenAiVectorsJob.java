package com.recsys.offline;

import com.recsys.common.embedding.VectorRevision;
import com.recsys.embedding.OpenAiCatalogClient;
import com.recsys.offline.persistence.mapper.dataset.DatasetMapper.Movie;
import com.recsys.offline.persistence.mapper.dataset.DatasetVectorMapper;
import com.recsys.persistence.spring.SpringSqlSessions;
import org.mybatis.spring.SqlSessionTemplate;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import static com.recsys.offline.ReleaseAuditPlan.require;

/** 显式单次计费。仅编码已固定的公开电影目录，用户画像完全在本地计算。 */
public final class OpenAiVectorsJob implements OfflineJob {
    static final String NAME = "catalog-openai-vectors";
    private final Environment env;

    public OpenAiVectorsJob(Environment env) { this.env = env; }

    @Override public String name() { return NAME; }

    /** 按电影数设硬上限，不对未知结果的付费请求自动重试。 */
    @Override public void run(ApplicationArguments args) throws Exception {
        require(args.getOptionNames().equals(Set.of("job", "scope", "item-budget"))
                && args.getNonOptionArgs().isEmpty() && NAME.equals(JobArguments.text(args, "job", "")));
        int budget = JobArguments.integer(args, "item-budget", 0);
        require(budget > 0 && budget <= 9742);
        var revision = VectorRevision.publicMovies(JobArguments.text(args, "scope", ""));
        var files = new DatasetPreflightJob(env.getProperty("recsys.offline.movielens-path", "./data/ml-latest-small"));
        var snapshot = files.snapshot(revision.cutoffSeconds());
        require(revision.dataset().equals(snapshot.summary().digest()));
        var movies = snapshot.movies().stream().collect(Collectors.toMap(Movie::itemId, Function.identity()));
        var client = new OpenAiCatalogClient(System.getenv("OPENAI_API_KEY"));
        var url = env.getRequiredProperty("DATASET_JDBC_URL");
        require(url.startsWith("jdbc:postgresql://"));
        // 单连接持有会话锁，外呼不持有数据库事务。关闭物理连接后允许新进程续跑。
        try (var source = new SingleConnectionDataSource(url, env.getRequiredProperty("DATASET_DB_USER"),
                env.getRequiredProperty("DATASET_DB_PASSWORD"), true)) {
            var mapper = new SqlSessionTemplate(SpringSqlSessions.create(source,
                    "classpath*:mapper/offline/dataset/*.xml")).getMapper(DatasetVectorMapper.class);
            require(mapper.lockCatalog());
            build(mapper, new TransactionTemplate(new DataSourceTransactionManager(source)),
                    revision, movies, budget, client::embedCatalog);
        }
    }

    /** 数据库只选择缺口。逐行核对后从受控文件取文本，不外发编号、评分或行为。 */
    static void build(DatasetVectorMapper mapper, TransactionTemplate tx, VectorRevision revision,
                      Map<Long,Movie> movies, int budget, Function<List<String>,List<float[]>> encode) {
        String version = revision.version();
        mapper.start(new DatasetVectorMapper.Release(version, revision.dataset(), revision.scope(), revision.cutoffSeconds()));
        var counts = mapper.counts(version);
        require(counts != null && counts.movies() == movies.size());
        int done = counts.items();
        while (budget > 0 && !counts.published()) {
            require(!Thread.currentThread().isInterrupted());
            var page = mapper.missing(version, Math.min(256, budget));
            if (page.isEmpty()) break;
            var texts = page.stream().map(row -> {
                var movie = movies.get(row.itemId());
                require(row.equals(movie));
                return movie.title().strip() + " " + movie.genres().replace('|', ' ');
            }).toList();
            var vectors = encode.apply(texts);
            require(vectors.size() == page.size());
            var rows = new ArrayList<DatasetVectorMapper.Input>();
            for (int i = 0; i < page.size(); i++) {
                var vector = vectors.get(i);
                double norm = 0;
                for (float v : vector) norm += (double) v * v;
                require(vector.length == 768 && Math.abs(norm - 1) < 0.001);
                rows.add(new DatasetVectorMapper.Input(page.get(i).itemId(), Arrays.toString(vector)));
            }
            require(mapper.append(version, rows) == rows.size());
            done += rows.size();
            budget -= rows.size();
            LoggerFactory.getLogger(OpenAiVectorsJob.class).info("公开电影向量已提交 {}/{}", done, counts.movies());
        }
        DatasetVectorsJob.finish(mapper, tx, version);
    }
}
