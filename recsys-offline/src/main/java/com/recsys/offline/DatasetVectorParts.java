package com.recsys.offline;

import com.recsys.common.embedding.EmbeddingClient;
import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.persistence.mapper.dataset.DatasetMapper.Movie;
import com.recsys.offline.persistence.mapper.jobs.JobRunMapper.Step;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** 在已预检的冻结快照上按实体分片，用户画像只能使用完整的正反馈历史。 */
final class DatasetVectorParts {
    static final String ITEM = "ITEM_VECTOR";
    static final String USER = "USER_VECTOR";
    private static final int SIZE = 128;
    private static final int DIM = 768;
    private final Map<Long, Movie> movies = new TreeMap<>();
    private final Map<Long, List<Long>> histories = new TreeMap<>();
    private final List<Long> itemIds;
    private final List<Long> userIds;

    /** 与已发布向量的 mean-positive-v2 一致，截点秒包含在内，半星整数 8～10 等权。 */
    DatasetVectorParts(DatasetPreflightJob.Snapshot snapshot, long cutoff) {
        if (cutoff <= 0) throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
        for (var movie : snapshot.movies()) {
            checkInterrupted();
            if (movies.put(movie.itemId(), movie) != null) throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID);
        }
        for (var rating : snapshot.ratings()) {
            checkInterrupted();
            if (rating.eventSeconds() > cutoff || rating.halfStars() < 8 || rating.halfStars() > 10) continue;
            if (!movies.containsKey(rating.itemId())) throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID);
            histories.computeIfAbsent(rating.userId(), ignored -> new ArrayList<>()).add(rating.itemId());
        }
        if (histories.isEmpty()) throw new PublicErrorException(ErrorCode.JOB_NO_BEHAVIOR);
        // 固定累加次序，避免相同输入因遍历顺序变化而使浮点末位不同。
        histories.values().forEach(ids -> ids.sort(Long::compare));
        itemIds = List.copyOf(movies.keySet());
        userIds = List.copyOf(histories.keySet());
    }

    /** 两阶段分别计数，便于恢复时验证已写分片的范围。 */
    List<Step> steps() {
        return List.of(new Step(ITEM, Math.ceilDiv(itemIds.size(), SIZE)),
                new Step(USER, Math.ceilDiv(userIds.size(), SIZE)));
    }

    long rows() { return (long) itemIds.size() + userIds.size(); }

    /** 以有序实体列表的偏移划界，不对稀疏或接近长整数上限的原始 ID 做加法。 */
    List<Long> ids(String step, int part) {
        List<Long> all;
        if (ITEM.equals(step)) all = itemIds;
        else if (USER.equals(step)) all = userIds;
        else throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
        if (part < 0 || part >= Math.ceilDiv(all.size(), SIZE)) {
            throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
        }
        int start = part * SIZE;
        return all.subList(start, Math.min(start + SIZE, all.size()));
    }

    /** 沿用 DatasetVectorsJob 的 title-genres-v1 编码，推理前禁止联网客户端。 */
    Map<Long, float[]> items(int part, EmbeddingClient client) throws Exception {
        if (!client.localOnly() || client.dimension() != DIM) {
            throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
        }
        var result = new LinkedHashMap<Long, float[]>();
        for (var id : ids(ITEM, part)) {
            checkInterrupted();
            var movie = movies.get(id);
            float[] vector = client.embedText(movie.title().strip() + " " + movie.genres().replace('|', ' '));
            checkInterrupted();
            requireUnit(vector, ErrorCode.JOB_EXECUTION_FAILED);
            result.put(id, vector.clone());
        }
        return result;
    }

    /** 均值先用双精度累加，再按 pgvector 的浮点均值向量做 L2 归一化。缺片不能降级为部分画像。 */
    Map<Long, float[]> users(int part, Map<Long, float[]> items) {
        var result = new LinkedHashMap<Long, float[]>();
        for (var user : ids(USER, part)) {
            var history = histories.get(user);
            var sum = new double[DIM];
            for (long id : history) {
                checkInterrupted();
                var item = items.get(id);
                requireUnit(item, ErrorCode.JOB_INPUT_INVALID);
                for (int i = 0; i < DIM; i++) sum[i] += item[i];
            }
            var profile = new float[DIM];
            for (int i = 0; i < DIM; i++) profile[i] = (float) (sum[i] / history.size());
            double length = norm(profile);
            if (!(length > 0)) throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID);
            for (int i = 0; i < DIM; i++) profile[i] = (float) (profile[i] / length);
            requireUnit(profile, ErrorCode.JOB_INPUT_INVALID);
            result.put(user, profile);
        }
        return result;
    }

    private static double norm(float[] vector) {
        double sum = 0;
        for (float x : vector) sum += (double) x * x;
        return Math.sqrt(sum);
    }

    /** 使用发布 SQL 的相同容差，拒绝零向量、非有限数及维度异常。 */
    private static void requireUnit(float[] vector, ErrorCode code) {
        if (vector == null || vector.length != DIM) throw new PublicErrorException(code);
        double length = norm(vector);
        if (!Double.isFinite(length) || length < .999 || length > 1.001) throw new PublicErrorException(code);
    }

    private static void checkInterrupted() {
        if (Thread.currentThread().isInterrupted()) throw new PublicErrorException(ErrorCode.JOB_INTERRUPTED);
    }
}
