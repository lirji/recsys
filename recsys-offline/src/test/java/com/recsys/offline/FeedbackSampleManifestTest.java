package com.recsys.offline;

import org.junit.jupiter.api.Test;
import java.nio.file.*;
import java.util.List;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.DefaultApplicationArguments;
import org.apache.ibatis.session.ResultHandler;
import org.apache.ibatis.executor.result.DefaultResultContext;
import com.recsys.offline.persistence.mapper.primary.TrainingSampleMapper;
import com.recsys.offline.persistence.mapper.primary.TrainingSampleMapper.*;
import com.recsys.common.error.PublicErrorException;
import static org.mockito.Mockito.*;
import static com.recsys.offline.FrozenFeedbackTest.*;
import static org.junit.jupiter.api.Assertions.*;

class FeedbackSampleManifestTest {
    @Test void legacyLabelsCannotIdentifyWhichExposureWasClicked() {
        var legacy = new GenSamplesImprJob.Positives();
        legacy.add(1, 2, 11, false); // 低分
        legacy.add(1, 2, 13, false); // 仅第二次曝光被点击
        legacy.add(1, 2, 13, false);
        assertArrayEquals(new int[]{1, 0}, legacy.label(1, 2, 10, 4));
        assertArrayEquals(new int[]{1, 0}, legacy.label(1, 2, 12, 4));
    }

    @TempDir Path dir;

    private DefaultApplicationArguments args(String name, long split) throws Exception {
        return new DefaultApplicationArguments("--sample-contract=v2", "--feedback-policy=v2",
                "--scope=test", "--dataset-id=" + DATA, "--sample-dir=" + dir.toRealPath().resolve(name),
                "--split-at-ms=" + split, "--cutoff-ms=" + (T + 120), "--neg-ratio=1");
    }

    private static TrainingSampleMapper inputs(double score) {
        var mapper = mock(TrainingSampleMapper.class);
        doAnswer(call -> {
            ResultHandler<CatalogCategory> sink = call.getArgument(1);
            var context = new DefaultResultContext<CatalogCategory>();
            for (long id : List.of(3L, 1L, 2L)) {
                context.nextResultObject(new CatalogCategory(id, "cat"));
                sink.handleResult(context);
            }
            return null;
        }).when(mapper).scanCategories(any(), any());
        when(mapper.feedback(any(), anyLong())).thenReturn(List.of(
                new FeedbackEvent(3, 1, 3, "RATING", 4d, 20000),
                new FeedbackEvent(2, 1, 2, "RATING", score, 10000),
                new FeedbackEvent(1, 1, 1, "RATING", 3.9, 10000)));
        return mapper;
    }

    @Test void simultaneousRatingsShareHistoryAndLowScoresBlockNegatives() throws Exception {
        var job = new GenSamplesMtJob(inputs(5));
        job.run(args("mt", 20000));
        var lines = Files.readAllLines(dir.resolve("mt/samples_mt.csv"));
        assertEquals(6, lines.size());
        assertTrue(lines.get(1).startsWith("1,0,1,1,cat,"));
        assertTrue(lines.get(3).startsWith("1,1,1,2,cat,"));
        for (int i = 1; i <= 4; i++) assertTrue(lines.get(i).endsWith(",,,0,0,train"));
        assertTrue(lines.get(5).endsWith(",2,cat,1,0,valid"));
        var m = JSON.readTree(Files.readAllBytes(dir.resolve("mt/samples.manifest.json")));
        assertEquals(1, m.at("/counts/valid/shortfall").asInt());
        assertThrows(FileAlreadyExistsException.class, () -> job.run(args("mt", 20000)));
        new GenSamplesJob(inputs(5), null).run(args("single", 20000));
        assertEquals(4, Files.readAllLines(dir.resolve("single/samples.csv")).size());
        verifyPython("single", "samples.csv", "RATING_PROXY");
        verifyPython("mt", "samples_mt.csv", "INTERACTION_PROXY");
    }

    // 显式开启跨语言复验，纯 JVM 构建不依赖 Python 环境。
    private void verifyPython(String name, String file, String kind) throws Exception {
        String python = System.getenv("RECSYS_CONTRACT_PYTHON");
        if (python == null) return;
        Path folder = dir.toRealPath().resolve(name);
        String hash = ExperimentReportBinding.digest(Files.readAllBytes(folder.resolve("samples.manifest.json")));
        var process = new ProcessBuilder(python, "-c",
                "import feedback_contract as fc,sys;fc.load_samples(sys.argv[1],sys.argv[2],{sys.argv[3]},['split'])",
                folder.resolve(file).toString(), hash, kind).directory(Path.of("train").toFile()).inheritIO().start();
        assertEquals(0, process.waitFor());
    }

    @Test void rejectsInvalidPolicyAndLeavesNoCompletionMarkerOnInvalidRating() throws Exception {
        for (String option : List.of("--leaky", "--min-rating=3", "--play-threshold=3", "--valid-frac=0.5")) {
            assertThrows(PublicErrorException.class, () -> FeedbackSampleManifest.enabled(
                    new DefaultApplicationArguments("--feedback-policy=v2", "--sample-contract=v2", option)));
        }
        assertThrows(PublicErrorException.class, () -> FeedbackSampleManifest.enabled(
                new DefaultApplicationArguments("--sample-contract=v2")));
        assertThrows(PublicErrorException.class, () -> new GenSamplesMtJob(inputs(6)).run(args("bad", 20000)));
        assertFalse(Files.exists(dir.resolve("bad/samples.manifest.json")));
        assertFalse(Files.exists(dir.resolve("bad/samples_mt.csv")));
    }

    @Test void visibleExportUsesExactlyTheFrozenRewardsAndExcludesOverlappingWindows() throws Exception {
        var path = dir.resolve("input.json");
        var pin = write(path, sample("test", DATA, "SANDBOX", T, 120, 4));
        var frozen = FrozenFeedback.read(new DefaultApplicationArguments("--observations=" + path, "--observations-sha256=" + pin));
        VisibleSampleExport.write(new FeedbackSampleManifest(args("visible", T + 20)), frozen);
        var m = JSON.readTree(Files.readAllBytes(dir.resolve("visible/samples.manifest.json")));
        assertEquals(3, m.at("/counts/train/excluded").asInt());
        assertEquals(2, m.at("/counts/train/duplicates").asInt());
        assertEquals(1, m.at("/counts/train/positive").asInt());
        assertEquals(pin, m.get("observationsSha").asText());
        VisibleSampleExport.write(new FeedbackSampleManifest(args("full", T + 30)), frozen);
        var rows = Files.readAllLines(dir.resolve("full/visible.csv")).subList(1, 5);
        assertEquals(frozen.bandit("test", DATA, 100001).rows(), rows.size());
        assertEquals(1, rows.stream().filter(r -> r.startsWith("1,")).count());
        assertEquals(0.25, frozen.result().metrics().get("visible_ctr"));
        verifyPython("full", "visible.csv", "VISIBLE_CLICK");
    }
}
