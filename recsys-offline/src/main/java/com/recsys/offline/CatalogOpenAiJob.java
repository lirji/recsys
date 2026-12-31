package com.recsys.offline;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.embedding.OpenAiCatalogClient;
import com.recsys.offline.DatasetCfParts.Score;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.core.env.Environment;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** 手工目录评估。只在本地按公开 MovieLens 批次生成相似物品，不接收用户查询或任意文本。 */
public final class CatalogOpenAiJob implements OfflineJob {
    static final String NAME = "catalog-openai";
    private static final String DATA = com.recsys.common.embedding.VectorRevision.PUBLIC_MOVIES;
    private static final long CUTOFF = com.recsys.common.embedding.VectorRevision.PUBLIC_CUTOFF;
    private static final int SHORTLIST = 20;
    private final Environment env;

    public CatalogOpenAiJob(Environment env) { this.env = env; }
    @Override public String name() { return NAME; }

    /** 只允许显式单作业调用。凭据只从环境读取，不接受命令行覆盖。 */
    @Override public void run(ApplicationArguments args) throws Exception {
        if (!args.getOptionNames().equals(Set.of("job", "item-id")) || !args.getNonOptionArgs().isEmpty()
                || !NAME.equals(JobArguments.text(args, "job", ""))) throw invalid();
        long item = JobArguments.longInteger(args, "item-id", 0);
        if (item <= 0) throw invalid();
        var client = new OpenAiCatalogClient(System.getenv("OPENAI_API_KEY"));
        var files = new DatasetPreflightJob(env.getProperty("recsys.offline.movielens-path", "./data/ml-latest-small"));
        var result = rank(files.snapshot(CUTOFF), item, client);
        LoggerFactory.getLogger(CatalogOpenAiJob.class).info(
                "公开目录重排完成 item={} embedding={} dimension={} rerank={} embeddingMs={} rerankMs={} "
                        + "swingCount={} semantic={} reranked={}",
                item, client.modelName(), client.dimension(), client.rerankModelName(),
                result.embeddingMs(), result.rerankMs(), result.count(), result.semantic(), result.reranked());
    }

    record Result(int count, List<Long> semantic, List<Long> reranked, long embeddingMs, long rerankMs) {}

    /** 线上向量和用户数据均不参与。物品号只在本地映射，外部模型只接收经过摘要校验的标题和类别。 */
    static Result rank(DatasetPreflightJob.Snapshot snapshot, long item, OpenAiCatalogClient client) {
        if (!DATA.equals(snapshot.summary().digest())) throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID);
        var swing = new DatasetSwingParts(snapshot, CUTOFF);
        var candidates = candidates(swing, item);
        var texts = new HashMap<Long, String>();
        for (var movie : snapshot.movies()) {
            texts.put(movie.itemId(), movie.title().strip() + " " + movie.genres().replace('|', ' '));
        }
        String reference = texts.get(item);
        var batch = new ArrayList<String>();
        batch.add(reference);
        for (var row : candidates) batch.add(texts.get(row.id()));
        long start = System.nanoTime();
        var vectors = client.embedBatch(List.copyOf(batch));
        long embeddingMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        var scores = new ArrayList<Score>();
        for (int i = 0; i < candidates.size(); i++) {
            double dot = 0;
            var vector = vectors.get(i + 1);
            for (int j = 0; j < vector.length; j++) dot += (double) vectors.getFirst()[j] * vector[j];
            scores.add(new Score(candidates.get(i).id(), dot));
        }
        var selected = scores.stream().sorted(Comparator.comparingDouble(Score::score).reversed()
                .thenComparingLong(Score::id)).limit(SHORTLIST).map(Score::id).toList();
        start = System.nanoTime();
        var order = client.rerank(reference, selected.stream().map(texts::get).toList());
        long rerankMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        if (order.size() != selected.size() || new HashSet<>(order).size() != order.size()
                || order.stream().anyMatch(i -> i < 0 || i >= selected.size())) {
            throw new PublicErrorException(ErrorCode.JOB_EXECUTION_FAILED);
        }
        return new Result(candidates.size(), selected, order.stream().map(selected::get).toList(), embeddingMs, rerankMs);
    }

    private static List<Score> candidates(DatasetSwingParts swing, long item) {
        int parts = swing.steps().getFirst().parts();
        for (int i = 0; i < parts; i++) {
            if (!swing.ids(i).contains(item)) continue;
            var rows = swing.compute(i).get(item);
            if (rows.size() >= 2) return rows;
            break;
        }
        throw new PublicErrorException(ErrorCode.JOB_NO_RECALL_OUTPUT);
    }

    private static PublicErrorException invalid() { return new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT); }
}
