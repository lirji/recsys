package com.recsys.offline;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.common.bandit.BanditModelDto;
import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.AbEvidenceJob.*;
import com.recsys.offline.FrozenFeedback.*;
import com.recsys.rank.FeatureAssembler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.DefaultApplicationArguments;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 固定四个曝光的独立真值。一次有效点击只能更新一次训练奖励。 */
class FrozenFeedbackTest {
    @TempDir Path dir;
    static final long T = 100000000;
    static final String DATA = "b".repeat(64);
    static final ObjectMapper JSON = new ObjectMapper();

    static Snapshot sample(String scope, String dataset, String source, long start, long delay, int count) {
        var plan = new Plan(scope, source, "home", "v3", "b3", "a".repeat(64), start, start + 100, 1,
                20, start + delay, true, count, 2, 0.05, 0.8, 0.01, 0.1, 0.1);
        List<Visible> visible = new ArrayList<>();
        List<Context> contexts = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            boolean onnx = i >= 2;
            String id = "e" + i, arm = onnx ? "onnx" : "v1";
            var fact = new Exposure(id, "u" + i, "item", start + i, source, true, arm, "v3", arm,
                    onnx ? "onnx" : "rule", "ok", onnx ? plan.modelSha() : "b3");
            visible.add(new Visible(scope, "home", "m1", start - 1, start + 100, true, fact));
            contexts.add(new Context(id, start - 1, List.of(1.0, i * 0.1, 0.3, 0.4, 0.2)));
        }
        List<Action> actions = new ArrayList<>();
        if (count > 0) {
            visible.add(visible.getFirst());
            for (String action : List.of("CLICK", "CLICK", "LIKE", "PLAY")) {
                actions.add(new Action(scope, "home", "m1", "v3", action,
                        new Click(action, "e0", "u0", "item", start + 1, source, true, "v1")));
            }
            actions.add(new Action(scope, "home", "m1", "v3", "CLICK",
                    new Click("bad", "e1", "u0", "item", start + 2, source, true, "v1")));
            actions.add(new Action(scope, "home", "m1", "v3", "CLICK",
                    new Click("edge", "e1", "u1", "item", start + 21, source, true, "v1")));
        }
        return new Snapshot(1, dataset, "test", "m1", plan, visible, actions, FeatureAssembler.FEATURE_ORDER, contexts);
    }

    static String write(Path path, Snapshot value) throws Exception {
        byte[] bytes = JSON.writeValueAsBytes(value);
        Files.write(path, bytes);
        return ExperimentReportBinding.digest(bytes);
    }

    private DefaultApplicationArguments args(Snapshot s) throws Exception {
        Path file = dir.resolve("snapshot.json");
        return new DefaultApplicationArguments("--observations=" + file, "--observations-sha256=" + write(file, s));
    }

    @Test void sameDenominatorForCtrAndModelIncludingDuplicateAndCrossSubjectClicks() throws Exception {
        var input = args(sample("test", DATA, "SANDBOX", T, 120, 4));
        var data = FrozenFeedback.read(input);
        var metrics = data.result().metrics();
        assertEquals(0.25, metrics.get("visible_ctr"));
        assertEquals(1, metrics.get("action_replays"));
        assertEquals(2, metrics.get("excluded_actions"));
        assertEquals(1, metrics.get("wrong_subject_or_item"));
        assertEquals(1, metrics.get("outside_horizon"));
        assertEquals("SANDBOX_VISIBLE", metrics.get("basis"));
        assertEquals("DIAGNOSTIC_ONLY", metrics.get("status"));
        var trained = data.bandit("test", DATA, 100001);
        assertEquals(4, trained.rows());
        var dto = JSON.readValue(trained.payload(), BanditModelDto.class);
        assertArrayEquals(new double[]{1, 0, 0.3, 0.4, 0.2}, dto.b());
        assertEquals(5.0, dto.a()[0][0]);
        assertThrows(PublicErrorException.class, () -> data.bandit("other", DATA, 100001));
        assertThrows(PublicErrorException.class, () -> data.bandit("test", DATA, 100000));
        new AbEvidenceJob().generate(input, dir);
        try (var files = Files.list(dir)) {
            String csv = Files.readString(files.filter(f -> f.toString().endsWith(".csv")).findFirst().orElseThrow());
            assertTrue(csv.contains("visible_ctr"));
            assertTrue(csv.contains("SANDBOX_VISIBLE"));
            assertFalse(csv.contains("u0"));
        }
    }

    @Test void noMatureWindowOrNoExposuresMeansUnknownAndNoTraining() throws Exception {
        for (var s : List.of(sample("test", DATA, "SANDBOX", T, 119, 4),
                sample("test", DATA, "SANDBOX", T, 120, 0))) {
            var data = FrozenFeedback.read(args(s));
            assertNull(data.result().metrics().get("visible_ctr"));
            assertNull(data.result().metrics().get("onnx_ctr"));
            assertNull(data.result().metrics().get("v1_ctr"));
            assertThrows(PublicErrorException.class, () -> data.bandit("test", DATA, 100001));
        }
    }

    @Test void blocksFutureFeaturesUnapprovedSourceAndConflictingReceipt() throws Exception {
        var s = sample("test", DATA, "VERIFIED_VISIBLE", T, 120, 4);
        s.contexts().set(0, new Context("e0", T, s.contexts().getFirst().dense()));
        var input = args(s);
        assertThrows(PublicErrorException.class, () -> FrozenFeedback.read(input, null));
        String pin = input.getOptionValues("observations-sha256").getFirst();
        var approved = FrozenFeedback.read(input, pin);
        assertThrows(PublicErrorException.class, () -> approved.bandit("test", DATA, 100001));
        s.visible().add(new Visible("test", "home", "m1", T-2, T+100, true, s.visible().getFirst().fact()));
        var changed = args(s);
        assertThrows(PublicErrorException.class, () -> FrozenFeedback.read(input, pin));
        assertThrows(PublicErrorException.class, () ->
                FrozenFeedback.read(changed, changed.getOptionValues("observations-sha256").getFirst()));
    }
}
