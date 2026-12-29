package com.recsys.offline;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.persistence.mapper.dataset.DatasetMapper.Movie;
import com.recsys.offline.persistence.mapper.dataset.DatasetMapper.Rating;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;

/** MovieLens small 输入只读预检。无 Mapper、无下载，不调用会清理旧场景的导入作业。 */
@Component
public final class DatasetPreflightJob implements OfflineJob {
    static final String NAME = "dataset-preflight";
    private static final Logger LOG = LoggerFactory.getLogger(DatasetPreflightJob.class);
    private static final int MAX_MOVIES = 100_000;
    private static final int MAX_RATINGS = 1_000_000;
    private final Path directory;

    public DatasetPreflightJob(@Value("${recsys.offline.movielens-path:./data/ml-latest-small}") String path) {
        directory = Path.of(path);
    }

    @Override
    public String name() {
        return NAME;
    }

    /** 强制给出秒级截点，防止自动使用当前时间导致同一输入无法复算。 */
    @Override
    public void run(ApplicationArguments args) throws Exception {
        long cutoff = cutoff(args);
        Summary result = inspect(cutoff);
        LOG.info("MovieLens small 预检通过，schema=1 截点={} 物品数={} 评分数={} 起止秒={}..{} 输入摘要={}",
                cutoff, result.movies(), result.ratings(), result.start(), result.end(), result.digest());
    }

    static long cutoff(ApplicationArguments args) {
        long cutoff = JobArguments.longInteger(args, "cutoff-seconds", 0);
        if (cutoff <= 0 || cutoff > 253402300799L) {
            throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
        }
        return cutoff;
    }

    /** 导入时保留本次校验使用的解析结果，避免二次开文件读到另一版。 */
    record Snapshot(Summary summary, List<Movie> movies, List<Rating> ratings) {}

    Snapshot snapshot(long cutoff) throws Exception {
        var movies = new ArrayList<Movie>();
        var ratings = new ArrayList<Rating>();
        var summary = parse(cutoff, movies, ratings);
        return new Snapshot(summary, List.copyOf(movies), List.copyOf(ratings));
    }

    record Summary(int movies, int ratings, long start, long end, String digest) {}
    private record RatingKey(long user, long movie) {}

    /** 摘要覆盖实际解析的两份文件和截点。乱序合法，同一用户与影片的多条评分需先清洗。 */
    Summary inspect(long cutoff) throws Exception {
        return parse(cutoff, null, null);
    }

    private Summary parse(long cutoff, List<Movie> movieRows, List<Rating> ratingRows) throws Exception {
        var movies = new HashSet<Long>();
        var ratings = new HashSet<RatingKey>();
        var hash = MessageDigest.getInstance("SHA-256");
        var input = MessageDigest.getInstance("SHA-256");
        hash.update(("movielens-small-v1/" + cutoff).getBytes(StandardCharsets.UTF_8));
        long start = Long.MAX_VALUE;
        long end = 0;
        try {
            try (var reader = open("movies.csv", input)) {
                check("movieId,title,genres".equals(reader.readLine()));
                for (String line; (line = reader.readLine()) != null;) {
                    check(line.chars().filter(c -> c == '"').count() % 2 == 0);
                    String[] row = ImportItemsJob.parseCsvLine(line);
                    check(row.length == 3 && !row[1].isBlank() && movies.size() < MAX_MOVIES);
                    long movie = Long.parseLong(row[0]);
                    check(movie > 0 && movies.add(movie));
                    if (movieRows != null) movieRows.add(new Movie(movies.size(), movie, row[1], row[2]));
                }
                check(!movies.isEmpty());
            }
            hash.update(input.digest());
            try (var reader = open("ratings.csv", input)) {
                check("userId,movieId,rating,timestamp".equals(reader.readLine()));
                for (String line; (line = reader.readLine()) != null;) {
                    String[] row = line.split(",", -1);
                    check(row.length == 4 && ratings.size() < MAX_RATINGS);
                    long user = Long.parseLong(row[0]);
                    long movie = Long.parseLong(row[1]);
                    double rating = Double.parseDouble(row[2]);
                    long seconds = Long.parseLong(row[3]);
                    check(user > 0 && movies.contains(movie) && ratings.add(new RatingKey(user, movie)));
                    check(rating >= 0.5 && rating <= 5 && rating * 2 == Math.rint(rating * 2));
                    check(seconds > 0 && seconds <= cutoff);
                    if (ratingRows != null) {
                        ratingRows.add(new Rating(ratings.size(), user, movie, (int) (rating * 2), seconds));
                    }
                    start = Math.min(start, seconds);
                    end = Math.max(end, seconds);
                }
                check(!ratings.isEmpty());
            }
            hash.update(input.digest());
            return new Summary(movies.size(), ratings.size(), start, end, HexFormat.of().formatHex(hash.digest()));
        } catch (NumberFormatException | java.nio.charset.CharacterCodingException invalid) {
            throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID);
        }
    }

    private BufferedReader open(String file, MessageDigest input) throws Exception {
        var path = directory.resolve(file);
        JobArguments.readableInput(path);
        check(Files.size(path) <= 64L * 1024 * 1024);
        return new BufferedReader(new InputStreamReader(new DigestInputStream(Files.newInputStream(path), input),
                StandardCharsets.UTF_8.newDecoder()));
    }

    private static void check(boolean ok) {
        if (!ok) {
            throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID);
        }
    }
}
