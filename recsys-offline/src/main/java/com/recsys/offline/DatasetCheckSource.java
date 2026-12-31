package com.recsys.offline;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.persistence.mapper.dataset.DatasetCheckMapper;
import com.recsys.offline.persistence.mapper.dataset.DatasetMapper;
import com.recsys.offline.persistence.mapper.dataset.DatasetCheckMapper.Range;
import com.recsys.offline.persistence.mapper.dataset.DatasetMapper.Header;
import com.recsys.offline.persistence.mapper.dataset.DatasetMapper.Movie;
import com.recsys.offline.persistence.mapper.dataset.DatasetMapper.Rating;
import com.recsys.offline.persistence.mapper.jobs.JobRunMapper.Step;
import com.recsys.persistence.spring.SpringSqlSessions;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.ToLongFunction;

/** 冻结文件确定分区，训练库只用于逐行核验。失败时不修改源数据，也不尝试重新导入。 */
final class DatasetCheckSource {
    private static final String CATALOG = "CATALOG_CHECK";
    private static final String BEHAVIOR = "BEHAVIOR_CHECK";
    private static final int PART_ROWS = 4096;
    private final DatasetCheckMapper mapper;
    private final DatasetMapper dataset;
    private final Header header;
    private final List<Slice<Movie>> movies;
    private final List<Slice<Rating>> ratings;

    private record Slice<T>(Range range, int offset, List<T> expected) {}
    private record Evidence(int schema, String inputSha, String partSha, int rows, List<Integer> bounds) {}

    /** 仅接受通过文件预检且同一摘要、同一截点已完整发布的版本。 */
    DatasetCheckSource(DataSource source, DatasetPreflightJob.Snapshot snapshot, long cutoff) throws Exception {
        var summary = snapshot.summary();
        header = new Header(summary.digest(), cutoff, snapshot.movies().size(), snapshot.ratings().size());
        var sessions = SpringSqlSessions.postgres(SpringSqlSessions.create(source,
                "classpath*:mapper/offline/dataset/*.xml"));
        mapper = sessions.getMapper(DatasetCheckMapper.class);
        dataset = sessions.getMapper(DatasetMapper.class);
        if (summary.movies() != header.movieCount() || summary.ratings() != header.ratingCount()
                || summary.end() > cutoff || !mapper.valid(header)) {
            throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID);
        }
        movies = slices(snapshot.movies(), Comparator.comparingLong(Movie::itemId), Movie::itemId);
        ratings = slices(snapshot.ratings(), Comparator.comparingLong(Rating::userId)
                .thenComparingLong(Rating::itemId), Rating::userId);
    }

    /** 词典查询复用同一训练库的只读配置，不从运行库解析词干。 */
    DatasetMapper dictionary() { return dataset; }

    /** 从已核验电影快照提取主类目，避免对照时读取其他版本的目录。 */
    java.util.Map<Long,String> categories() {
        var categories = new java.util.HashMap<Long,String>();
        for (var part : movies) {
            for (var movie : part.expected()) {
                categories.put(movie.itemId(), DatasetTimeline.primaryCategory(movie.genres()));
            }
        }
        return categories;
    }

    /** 投影仅在所有来源分片通过核对后调用。复用冻结行，避免再次读取整批训练库评分。 */
    void verifiedRatings(java.util.function.Consumer<Rating> visitor) throws InterruptedException {
        for (var part : ratings) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            part.expected().forEach(visitor);
        }
    }

    /** 发布清单汇总须与完整快照行数相等。 */
    long rows() { return (long) header.movieCount() + header.ratingCount(); }
    /** 先验证目录，再检查预检已确认外键与截点的完整行为序列。 */
    List<Step> steps() {
        return List.of(new Step(CATALOG, movies.size()), new Step(BEHAVIOR, ratings.size()));
    }

    /** 每片多读一条以发现额外行。保留源行号参与对比，防止计数相同但数据漂移。 */
    String compute(String step, int part) throws Exception {
        Slice<?> slice;
        List<?> actual;
        if (CATALOG.equals(step) && part >= 0 && part < movies.size()) {
            slice = movies.get(part);
            actual = mapper.movies(header, slice.range());
        } else if (BEHAVIOR.equals(step) && part >= 0 && part < ratings.size()) {
            slice = ratings.get(part);
            actual = mapper.ratings(header, slice.range());
        } else {
            throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
        }
        if (!slice.expected().equals(actual)) throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID);
        // 检查点只记录排序后的行偏移和摘要，不暴露真实用户区间、片名或评分。
        String digest = JobRunService.hash(ReleaseAuditPlan.JSON.writeValueAsBytes(actual));
        return ReleaseAuditPlan.JSON.writeValueAsString(new Evidence(1, header.datasetId(), digest,
                actual.size(), List.of(slice.offset(), slice.offset() + actual.size())));
    }

    /** 末尾延伸到整个主体结束。区间从 1 覆盖到最大正整数，稀疏 ID 的空隙也纳入核验。 */
    private static <T> List<Slice<T>> slices(List<T> input, Comparator<T> order, ToLongFunction<T> key) {
        var sorted = input.stream().sorted(order).toList();
        var result = new ArrayList<Slice<T>>();
        for (int start = 0; start < sorted.size();) {
            int end = Math.min(start + PART_ROWS, sorted.size());
            while (end < sorted.size() && key.applyAsLong(sorted.get(end - 1)) == key.applyAsLong(sorted.get(end))) {
                end++;
            }
            long lower = start == 0 ? 1 : key.applyAsLong(sorted.get(start));
            Long upper = end == sorted.size() ? null : key.applyAsLong(sorted.get(end));
            result.add(new Slice<>(new Range(lower, upper, end - start + 1), start, sorted.subList(start, end)));
            start = end;
        }
        return List.copyOf(result);
    }
}
