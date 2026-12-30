package com.recsys.offline;

import com.recsys.common.bandit.BanditModelDto;
import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.AbEvidenceJob.Click;
import com.recsys.offline.AbEvidenceJob.Exposure;
import com.recsys.offline.FrozenFeedback.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.DefaultApplicationArguments;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static com.recsys.offline.FrozenFeedbackTest.*;
import static org.junit.jupiter.api.Assertions.*;

/** 所有读者使用同一份冻结字节。跨臂用户仍按首次分组，整批指标只读取一次。 */
class FrozenFeedbackParityTest {
    @TempDir Path dir;

    private DefaultApplicationArguments freeze(Snapshot snapshot) throws Exception {
        Path file = Files.createTempFile(dir, "batch-", ".json");
        String hash = write(file, snapshot);
        return new DefaultApplicationArguments("--observations=" + file, "--observations-sha256=" + hash);
    }

    private Path report(DefaultApplicationArguments input, String revision) throws Exception {
        Path folder = dir.resolve(revision);
        new AbEvidenceJob().generate(input, folder);
        try (var files = Files.list(folder)) {
            return files.filter(f -> f.toString().endsWith(".csv")).findFirst().orElseThrow();
        }
    }

    @Test void reportBanditAndBothTrainingFormatsShareOneBatch() throws Exception {
        var snapshot = sample("test", DATA, "SANDBOX", T, 120, 4);
        // 第三次可见来自首臂同一用户，两个臂实际分母为 3 和 1。
        var e = snapshot.visible().get(2);
        var f = e.fact();
        var crossed = new Exposure(f.id(), "u0", f.item(), f.at(), f.traffic(), true, f.arm(), f.version(),
                f.requested(), f.served(), f.reason(), f.artifact());
        snapshot.visible().set(2, new Visible(e.scope(), e.scene(), e.policy(), e.issued(), e.expires(), true, crossed));
        var input = freeze(snapshot);
        var data = FrozenFeedback.read(input);
        var lines = Files.readAllLines(report(input, "first"));
        var header = Arrays.asList(lines.getFirst().split(",", -1));
        assertEquals(header.size(), new HashSet<>(header).size());
        assertEquals(List.of("bucket", "impressions", "clicks", "ctr", "users"), header.subList(0, 5));
        assertEquals(3, lines.size());
        int visible = 0, clicked = 0;
        for (String line : lines.subList(1, 3)) {
            String[] row = line.split(",", -1);
            assertEquals(header.size(), row.length);
            assertEquals(data.hash(), row[header.indexOf("input_sha256")]);
            assertEquals("4", row[header.indexOf("unique_visible")]);
            assertEquals("1", row[header.indexOf("unique_clicked")]);
            assertEquals("0.25", row[header.indexOf("visible_ctr")]);
            assertEquals("1", row[header.indexOf("crossed_users")]);
            assertTrue(row[header.indexOf("blockers")].contains("LOW_SAMPLE"));
            assertEquals(row[0].equals("v1") ? "3" : "1", row[1]);
            visible += Integer.parseInt(row[1]);
            clicked += Integer.parseInt(row[2]);
        }
        assertEquals(4, visible);
        assertEquals(1, clicked);
        var bandit = data.bandit("test", DATA, 100001);
        assertEquals(visible, bandit.rows());
        assertEquals((double) clicked, JSON.readValue(bandit.payload(), BanditModelDto.class).b()[0]);

        Path samples = dir.toRealPath().resolve("samples");
        VisibleSampleExport.write(new FeedbackSampleManifest(new DefaultApplicationArguments("--scope=test",
                "--sample-dir=" + samples, "--dataset-id=" + DATA, "--split-at-ms=" + (T + 50),
                "--cutoff-ms=" + (T + 120))), data);
        var csv = Files.readAllLines(samples.resolve("visible.csv"));
        var targets = new ObjectiveSamplesJob.Targets(1, data.hash(), "test", DATA, "release-1", "SANDBOX",
                "test", T + 50, T + 70, T + 120, true, List.of(), List.of());
        var objectives = ObjectiveSamplesJob.build(data, targets, "c".repeat(64), 100001);
        assertEquals(visible, objectives.rows().size());
        assertEquals(visible + 1, csv.size());
        for (int i = 0; i < visible; i++) {
            var row = objectives.rows().get(i);
            String[] fields = csv.get(i+1).split(",");
            assertEquals(i == 0 ? 1 : 0, row.click());
            assertEquals(row.click(), Integer.parseInt(fields[0]));
            for (int j = 0; j < 5; j++) assertEquals(row.dense().get(j), Double.valueOf(fields[j+1]));
        }
    }

    @Test void lateArrivalNeedsNewRevisionAndCannotRewritePreviousReport() throws Exception {
        var snapshot = sample("test", DATA, "SANDBOX", T, 120, 4);
        var original = freeze(snapshot);
        Path first = report(original, "r1");
        byte[] bytes = Files.readAllBytes(first);
        snapshot.actions().add(new Action("test", "home", "m1", "v3", "CLICK",
                new Click("late", "e1", "u1", "item", T + 2, "SANDBOX", true, "v1")));
        var revised = freeze(snapshot);
        assertNotEquals(FrozenFeedback.read(original).hash(), FrozenFeedback.read(revised).hash());
        assertEquals(0.5, FrozenFeedback.read(revised).result().metrics().get("visible_ctr"));
        report(revised, "r2");
        assertArrayEquals(bytes, Files.readAllBytes(first));
        assertEquals(0.25, FrozenFeedback.read(original).result().metrics().get("visible_ctr"));
        snapshot.actions().add(new Action("test", "home", "m1", "v3", "CLICK",
                new Click("late", "e1", "u1", "item", T + 3, "SANDBOX", true, "v1")));
        var conflict = freeze(snapshot);
        assertThrows(PublicErrorException.class, () -> FrozenFeedback.read(conflict));
    }

    @Test void gapFreeButIncorrectSourceTotalIsStillIncomplete() throws Exception {
        var snapshot = sample("test", DATA, "SANDBOX", T, 120, 4);
        snapshot.visible().remove(3);
        var frozen = FrozenFeedback.read(freeze(snapshot));
        assertEquals("INCOMPLETE", frozen.result().metrics().get("window_state"));
        assertNull(frozen.result().metrics().get("visible_ctr"));
        assertThrows(PublicErrorException.class, () -> frozen.trainingRows("test", DATA, 100001));
    }
}
