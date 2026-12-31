package com.recsys.offline;

import com.recsys.offline.DatasetSampleBuild.Evidence;
import com.recsys.offline.persistence.mapper.jobs.JobRunMapper.Part;
import org.springframework.boot.DefaultApplicationArguments;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

import static com.recsys.offline.DatasetSampleBuild.*;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** 成功清单的显式导出。两份训练目录整体交接，既有同名文件只能逐字节复核。 */
final class DatasetSampleExport {
    private static final String MANIFEST = "samples.manifest.json";
    private static final List<String> OUTPUTS = List.of("single/samples.csv", "single/" + MANIFEST,
            "multi/samples_mt.csv", "multi/" + MANIFEST);
    record Result(String single, String multi) {}

    private final DatasetBuildPlan plan;
    private final String id;
    private final BuildPartFiles features, samples;
    private final Map<String, List<Evidence>> pages = Map.of(FEATURES, new ArrayList<>(),
            SINGLE, new ArrayList<>(), MULTI, new ArrayList<>());
    private final long split;

    private DatasetSampleExport(Path root, DatasetBuildPlan plan, String id, List<Part> parts) throws IOException {
        this.plan = plan;
        this.id = id;
        features = new BuildPartFiles(root, id, BuildPartFiles.Kind.FEATURES);
        samples = new BuildPartFiles(root, id, BuildPartFiles.Kind.SAMPLES);
        var key = plan.key(id);
        for (var part : parts) {
            check(part.equals(JobRunService.signed(key, part.step(), part.part(), part.payload())));
            var list = pages.get(part.step());
            if (list == null) continue;
            check(list.size() == part.part());
            list.add(ReleaseAuditPlan.JSON.readValue(part.payload(), Evidence.class));
        }
        var frames = pages.get(FEATURES);
        check(!frames.isEmpty());
        split = frames.getFirst().split();
        check(split > 0 && split <= plan.cutoff());
        for (var list : pages.values()) {
            check(list.size() == frames.size());
            for (var page : list) check(page.schema() == 5 && page.dimensions() == plan.dimensions() && page.split() == split);
        }
    }

    /** 清单摘要来自成功运行的只读视图，外部不能指定任意分片路径或目标文件名。 */
    static Result write(Path root, DatasetBuildPlan plan, String id, String sha, List<Part> parts) throws IOException {
        check(plan.samples() && DatasetBuildWork.manifest(parts).equals(sha));
        var export = new DatasetSampleExport(root, plan, id, parts);
        Path target = root.resolve(id + "-" + sha);
        Path temp = Files.createTempDirectory(root, ".export-");
        boolean moved = false;
        try {
            export.merge(temp.resolve("single"), false);
            export.merge(temp.resolve("multi"), true);
            var result = new Result(FeedbackSampleManifest.digest(temp.resolve("single/" + MANIFEST)),
                    FeedbackSampleManifest.digest(temp.resolve("multi/" + MANIFEST)));
            if (!Files.exists(target, NOFOLLOW_LINKS)) {
                try {
                    Files.move(temp, target);
                    moved = true;
                } catch (FileAlreadyExistsException concurrent) {
                    // 其他导出者已先交接，仍需逐项复核。
                }
            }
            if (!moved) {
                for (String name : OUTPUTS) {
                    Path file = target.resolve(name);
                    check(Files.isRegularFile(file, NOFOLLOW_LINKS) && file.toRealPath().equals(file)
                            && Files.mismatch(file, temp.resolve(name)) == -1);
                }
            }
            return result;
        } finally {
            if (!moved) {
                // 只清理本次创建的临时目录及已知文件，绝不删除旧产物。
                for (var name : OUTPUTS) Files.deleteIfExists(temp.resolve(name));
                for (var dir : List.of("single", "multi")) {
                    var child = temp.resolve(dir);
                    for (var name : List.of(".samples.csv.tmp", ".samples_mt.csv.tmp", ".manifest.tmp"))
                        Files.deleteIfExists(child.resolve(name));
                    Files.deleteIfExists(child);
                }
                Files.deleteIfExists(temp);
            }
        }
    }

    private void merge(Path out, boolean multi) throws IOException {
        var args = new ArrayList<>(List.of("--scope=" + plan.scope(), "--dataset-id=" + plan.datasetId(),
                "--sample-dir=" + out, "--seed=" + DatasetTimeline.SEED, "--split-at-ms=" + split * 1000L,
                "--cutoff-ms=" + (plan.cutoff() * 1000L + 1)));
        if (plan.dimensions() == 8) args.add("--extended-features");
        var manifest = new FeedbackSampleManifest(new DefaultApplicationArguments(args.toArray(String[]::new)));
        String step = multi ? MULTI : SINGLE;
        var header = DatasetSampleCsv.render(List.of(), multi, plan.dimensions(), split);
        var columns = List.of(new String(header.bytes(), StandardCharsets.UTF_8).strip().split(","));
        manifest.publish("training_v1.published_rating", multi ? "INTERACTION_PROXY" : "RATING_PROXY", columns, null, () -> {
            for (int i = 0; i < pages.get(step).size(); i++) {
                var evidence = pages.get(step).get(i);
                var feature = pages.get(FEATURES).get(i);
                var events = frame(features, id, i, feature.partSha(), plan.dimensions(), split);
                var page = DatasetSampleCsv.render(events, multi, plan.dimensions(), split);
                check(feature.rows() == events.size() && page.rows() == evidence.rows() && page.train() == evidence.train()
                        && page.positive() == evidence.positive() && page.shortfall() == evidence.shortfall()
                        && page.excluded() == evidence.excluded()
                        && Arrays.equals(page.bytes(), samples.read(step, i, evidence.partSha(), MAX_BYTES)));
                manifest.append(page, events, multi);
            }
        });
    }
}
