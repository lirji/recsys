package com.recsys.offline;

import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.DatasetCfParts.Score;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 文件即使拥有正确的摘要，也必须符合所属计划、步骤和完整行契约。 */
class CfPartStoreTest {
    private static final String PLAN = "a".repeat(64);
    @TempDir Path directory;

    @Test void rankedRowsPreserveEmptyTargetsAndSeparateIdSpaces() throws Exception {
        var store = new CfPartStore(directory.toRealPath(), PLAN);
        var rows = Map.of(1L, List.of(new Score(1, 1), new Score(5, 1)), 2L, List.<Score>of());
        var sha = store.write("USER_CF", 1, rows);
        assertEquals(sha, store.write("USER_CF", 1, rows));
        assertEquals(rows, store.read("USER_CF", 1, sha, List.of(1L, 2L)));
        assertThrows(PublicErrorException.class, () -> store.read("USER_CF", 1, sha, List.of(1L, 3L)));
        assertThrows(PublicErrorException.class, () -> store.write("ITEM_CF", 1, rows));
        assertThrows(PublicErrorException.class, () -> store.write("USER_VECTOR", 1, rows));
    }

    @Test void rejectInvalidScoresAndUnstableTies() throws Exception {
        var store = new CfPartStore(directory.toRealPath(), PLAN);
        for (var scores : List.of(List.of(new Score(2, Double.NaN)), List.of(new Score(2, 0)),
                List.of(new Score(2, 1), new Score(2, .1)), List.of(new Score(3, 1), new Score(2, 1)),
                List.of(new Score(2, .1), new Score(3, 1)))) {
            assertThrows(PublicErrorException.class, () -> store.write("ITEM_CF", 0, Map.of(1L, scores)));
        }
    }

    @Test void matchingDigestDoesNotExcuseTruncationTrailingBytesOrWrongPartition() throws Exception {
        var store = new CfPartStore(directory.toRealPath(), PLAN);
        var sha = store.write("ITEM_CF", 0, Map.of(1L, List.of(new Score(2, 1))));
        byte[] data = Files.readAllBytes(directory.resolve(PLAN + "-ITEM_CF-0-" + sha + ".cf"));
        var files = new BuildPartFiles(directory.toRealPath(), PLAN, BuildPartFiles.Kind.CF);
        for (int length : List.of(data.length - 1, data.length + 1)) {
            var altered = files.write("ITEM_CF", 0, Arrays.copyOf(data, length));
            assertThrows(PublicErrorException.class, () -> store.read("ITEM_CF", 0, altered, List.of(1L)));
        }
        files.write("ITEM_CF", 1, data);
        assertThrows(PublicErrorException.class, () -> store.read("ITEM_CF", 1, sha, List.of(1L)));
    }
}
