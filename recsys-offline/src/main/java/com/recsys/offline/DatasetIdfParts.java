package com.recsys.offline;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.common.query.QueryTokens;
import com.recsys.offline.persistence.mapper.dataset.DatasetMapper;
import com.recsys.offline.persistence.mapper.dataset.DatasetMapper.Movie;

import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/** 逐片累计文档频次，最后按完整语料计算权重。每个运行尝试独占归并状态。 */
final class DatasetIdfParts {
    private static final int DOCUMENTS = 512;
    private static final int TOKENS = 2000;
    private final List<Movie> movies;
    private final DatasetMapper mapper;
    private final Map<String, Long> frequencies = new TreeMap<>();
    private final Map<String, String> aliases = new TreeMap<>();
    private int next;
    private List<String> pinned;

    /** 只绑定这批文档实际用到的词典输出。逐片哈希，运行账不记录词条。 */
    String pin() {
        require(pinned == null);
        var hashes = new java.util.ArrayList<String>();
        for (int i = 0; i < count(); i++) hashes.add(digest(compute(i)));
        pinned = List.copyOf(hashes);
        return JobRunService.hash(String.join("", hashes).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    }

    private static String digest(Slice slice) {
        try {
            return JobRunService.hash(ReleaseAuditPlan.JSON.writeValueAsBytes(slice));
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID, invalid);
        }
    }

    /** 按字符串自然顺序固定输出，避免重复运行受哈希表遍历顺序影响。 */
    record Slice(int documents, Map<String, Long> frequencies, Map<String, String> aliases) {
        Slice {
            frequencies = ordered(frequencies);
            aliases = ordered(aliases);
        }
    }

    DatasetIdfParts(DatasetPreflightJob.Snapshot snapshot, DatasetMapper mapper) {
        this.mapper = mapper;
        movies = snapshot.movies().stream().sorted(Comparator.comparingLong(Movie::itemId)).toList();
        require(!movies.isEmpty() && snapshot.summary().movies() == movies.size());
        long previous = 0;
        for (Movie movie : movies) {
            checkInterrupted();
            require(movie.itemId() > previous);
            previous = movie.itemId();
        }
    }

    int count() { return Math.ceilDiv(documents(), DOCUMENTS); }
    int documents() { return movies.size(); }

    int size(int part) {
        if (part < 0 || part >= count()) throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
        return Math.min(DOCUMENTS, documents() - part * DOCUMENTS);
    }

    /** 使用冻结批次相同的 PostgreSQL 词干规则。停用词文档也计入分母，别名允许跨片命中词干。 */
    Slice compute(int part) {
        checkInterrupted();
        int start = part * DOCUMENTS;
        var page = movies.subList(start, start + size(part));
        var docs = mapper.documents(page);
        require(docs.size() == page.size());
        var df = new TreeMap<String, Long>();
        var raw = new TreeSet<String>();
        for (int i = 0; i < docs.size(); i++) {
            checkInterrupted();
            var doc = docs.get(i);
            require(doc.itemId() == page.get(i).itemId() && doc.content() != null && doc.words() != null);
            raw.addAll(QueryTokens.tokenize(doc.content()));
            for (String word : new HashSet<>(doc.words())) {
                require(word != null && !word.isBlank());
                df.merge(word, 1L, Long::sum);
            }
        }
        var tokens = List.copyOf(raw);
        var stems = new TreeMap<String, String>();
        for (int i = 0; i < tokens.size(); i += TOKENS) {
            checkInterrupted();
            var batch = tokens.subList(i, Math.min(tokens.size(), i + TOKENS));
            for (var row : mapper.lexemes(batch)) {
                require(Collections.binarySearch(batch, row.raw()) >= 0 && row.lexeme() != null
                        && !row.lexeme().isBlank() && stems.putIfAbsent(row.raw(), row.lexeme()) == null);
            }
        }
        var slice = new Slice(page.size(), df, stems);
        require(pinned == null || pinned.get(part).equals(digest(slice)));
        return slice;
    }

    /** 验证完整个分片再推进位置，拒绝缺片、重复、频次越界和跨片词干冲突。 */
    void accept(int part, Slice slice) {
        checkInterrupted();
        require(part == next && slice != null && slice.documents() == size(part));
        slice.frequencies().forEach((word, n) -> require(!word.isBlank() && n != null && n > 0 && n <= slice.documents()));
        slice.aliases().forEach((raw, stem) -> {
            require(!raw.isBlank() && stem != null && !stem.isBlank());
            require(stem.equals(aliases.getOrDefault(raw, stem)));
        });
        slice.frequencies().forEach((word, n) -> frequencies.merge(word, n, Long::sum));
        aliases.putAll(slice.aliases());
        next++;
    }

    /** 在全部文档片通过后才计算对数，沿用旧索引的最小频次和小数精度。 */
    IdfJob.IdfSnapshot finish() {
        checkInterrupted();
        require(next == count());
        if (frequencies.isEmpty()) throw new PublicErrorException(ErrorCode.JOB_NO_RECALL_OUTPUT);
        var result = IdfJob.snapshot(documents(), 1, frequencies, aliases);
        return new IdfJob.IdfSnapshot(documents(), ordered(result.lexemes()), ordered(result.rawTerms()));
    }

    private static <T> Map<String, T> ordered(Map<String, T> values) {
        require(values != null);
        return Collections.unmodifiableMap(new TreeMap<>(values));
    }

    private static void require(boolean ok) {
        if (!ok) throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID);
    }

    private static void checkInterrupted() {
        if (Thread.currentThread().isInterrupted()) throw new PublicErrorException(ErrorCode.JOB_INTERRUPTED);
    }
}
