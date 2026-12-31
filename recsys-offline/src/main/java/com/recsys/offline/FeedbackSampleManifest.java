package com.recsys.offline;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.rank.FeatureAssembler;
import org.springframework.boot.ApplicationArguments;

import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;

/** v2 只在全新目录写出。清单是完成标记，失败目录不复用。 */
final class FeedbackSampleManifest {
    static final String POLICY_SHA = "ddf85a6ad2517fc3861eb6a249174d1706f1474be572808888d7d4bcf8bd0f25";
    private static final ObjectMapper JSON = new ObjectMapper();
    final String scope, dataset;
    final long cutoff, split, seed;
    final List<String> dense;
    private final Path directory;
    private final Map<String, Counts> counts = Map.of("train", new Counts(), "valid", new Counts());
    private BufferedWriter writer;

    static final class Counts {
        public long rows, positive, negative, excluded, duplicates, shortfall;
    }

    static void require(boolean ok) {
        if (!ok) throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
    }

    /** 旧命令仍按原口径执行，显式新版本不可回落到旧写出器。 */
    static boolean enabled(ApplicationArguments args) {
        String version = JobArguments.text(args, "sample-contract", "legacy");
        if ("legacy".equals(version)) return false;
        require("v2".equals(version) && "v2".equals(JobArguments.text(args, "feedback-policy", ""))
                && JobArguments.decimal(args, "min-rating", 4) == 4);
        for (String key : List.of("leaky", "play-threshold", "position-proxy", "hard-neg-ratio",
                "valid-frac", "max-ts", "window-hours")) require(!args.containsOption(key));
        return true;
    }

    FeedbackSampleManifest(ApplicationArguments args) {
        scope = JobArguments.text(args, "scope", "");
        dataset = JobArguments.text(args, "dataset-id", "");
        directory = Path.of(JobArguments.text(args, "sample-dir", ""));
        cutoff = JobArguments.longInteger(args, "cutoff-ms", 0);
        split = JobArguments.longInteger(args, "split-at-ms", 0);
        seed = JobArguments.longInteger(args, "seed", 42);
        dense = args.containsOption("extended-features") ? FeatureAssembler.EXTENDED_ORDER : FeatureAssembler.FEATURE_ORDER;
        require(scope.matches("[a-zA-Z0-9_.-]{1,64}") && dataset.matches("[0-9a-f]{64}")
                && directory.isAbsolute() && directory.normalize().equals(directory) && cutoff > split && split > 0);
    }

    Counts counts(long ms) { return counts.get(partition(ms)); }
    private String partition(long ms) { return ms < split ? "train" : "valid"; }

    /** 训练标签只按主目标计数，双目标的高分须另满足交互约束。 */
    void row(long ms, boolean positive, StringJoiner fields) throws IOException {
        Counts c = counts(ms);
        c.rows++;
        if (positive) c.positive++; else c.negative++;
        writer.write(fields.add(partition(ms)).toString());
        writer.newLine();
    }

    /** 拼接已经复算核验的样本片，按原事件时间独立统计训练集和验证集。 */
    void append(DatasetSampleCsv.Page page, List<DatasetTimeline.Event> events, boolean multi) throws IOException {
        String text = new String(page.bytes(), java.nio.charset.StandardCharsets.UTF_8);
        writer.write(text.substring(text.indexOf('\n') + 1));
        for (var event : events) {
            Counts c = counts(event.seconds() * 1000L);
            if (!multi && !event.liked()) {
                c.excluded++;
                continue;
            }
            int n = (multi ? event.multiNegatives() : event.singleNegatives()).size();
            c.rows += 1 + n;
            c.positive++;
            c.negative += n;
            c.shortfall += DatasetTimeline.NEGATIVES - n;
        }
    }

    interface Export { void write() throws IOException; }

    void publish(String source, String kind, List<String> columns, String observations, Export export) throws IOException {
        require(directory.getParent().toRealPath().equals(directory.getParent()));
        Files.createDirectory(directory);
        boolean mt = kind.equals("INTERACTION_PROXY");
        String name = mt ? "samples_mt.csv" : kind.equals("VISIBLE_CLICK") ? "visible.csv" : "samples.csv";
        Path csv = directory.resolve("." + name + ".tmp");
        String header = String.join(",", columns);
        try (var out = Files.newBufferedWriter(csv, StandardOpenOption.CREATE_NEW)) {
            writer = out;
            out.write(header);
            out.newLine();
            export.write();
        }
        long expected = counts.values().stream().mapToLong(c -> c.rows).sum();
        try (var reader = Files.newBufferedReader(csv)) {
            require(expected > 0 && header.equals(reader.readLine()));
            long actual = 0;
            for (String line; (line = reader.readLine()) != null; actual++)
                require(line.split(",", -1).length == columns.size());
            require(expected == actual);
        }
        var m = new TreeMap<String,Object>();
        m.put("schema", 2);
        m.put("scope", scope);
        m.put("datasetId", dataset);
        m.put("source", source);
        m.put("kind", kind);
        m.put("policy", "v2");
        m.put("policySha", POLICY_SHA);
        m.put("playThreshold", null);
        m.put("cutoffMs", cutoff);
        m.put("splitAtMs", split);
        m.put("columns", columns);
        m.put("denseOrder", dense);
        m.put("sequenceOrder", mt ? List.of("seq_items","seq_cats","seq_len") : List.of());
        m.put("seed", seed);
        m.put("counts", new TreeMap<>(counts));
        m.put("csvSha", digest(csv));
        if (observations != null) m.put("observationsSha", observations);
        Path tmp = directory.resolve(".manifest.tmp");
        Files.write(tmp, JSON.writeValueAsBytes(m), StandardOpenOption.CREATE_NEW);
        Files.move(csv, directory.resolve(name), StandardCopyOption.ATOMIC_MOVE);
        Files.move(tmp, directory.resolve("samples.manifest.json"), StandardCopyOption.ATOMIC_MOVE);
    }

    static String digest(Path file) throws IOException {
        try {
            var hash = MessageDigest.getInstance("SHA-256");
            try (var in = new DigestInputStream(Files.newInputStream(file), hash)) {
                in.transferTo(OutputStream.nullOutputStream());
            }
            return HexFormat.of().formatHex(hash.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
