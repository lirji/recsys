package com.recsys.offline;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** 使用临时目录和真实文件系统，验证未知响应重试、并发接管、引用错位和损坏。 */
class VectorPartStoreTest {
    private static final String PLAN = "a".repeat(64);
    private static final String ITEM = "ITEM_VECTOR";
    private static final String USER = "USER_VECTOR";
    @TempDir Path temp;
    private Path root;
    private VectorPartStore store;

    @BeforeEach void setup() throws Exception {
        root = temp.toRealPath();
        store = new VectorPartStore(root, PLAN);
    }

    private static float[] vector(int axis) {
        var values = new float[768];
        values[axis] = 1;
        return values;
    }

    private Path file(String step, int part, String sha) {
        return root.resolve(PLAN + "-" + step + "-" + part + "-" + sha + ".vec");
    }

    @Test void roundTripSortsIdsAndBindsTheEntirePartIdentity() throws Exception {
        var rows = new LinkedHashMap<Long, float[]>();
        rows.put(Long.MAX_VALUE, vector(0));
        rows.put(3L, vector(767));
        var sha = store.write(ITEM, 0, rows);
        assertEquals(sha, store.write(ITEM, 0, rows.reversed()));
        var ids = List.of(3L, Long.MAX_VALUE);
        var loaded = store.read(ITEM, 0, sha, ids);
        assertEquals(ids, List.copyOf(loaded.keySet()));
        for (long id : ids) assertArrayEquals(rows.get(id), loaded.get(id));
        assertThrows(PublicErrorException.class, () -> store.read(ITEM, 0, sha, ids.reversed()));
        assertThrows(PublicErrorException.class, () -> store.read(ITEM, 0, sha, List.of(3L, 4L)));
        // 即使字节与摘要匹配，搬到另一分区、步骤或计划也不可用。
        Files.copy(file(ITEM, 0, sha), file(ITEM, 1, sha));
        Files.copy(file(ITEM, 0, sha), file(USER, 0, sha));
        assertThrows(PublicErrorException.class, () -> store.read(ITEM, 1, sha, ids));
        assertThrows(PublicErrorException.class, () -> store.read(USER, 0, sha, ids));
        String other = "b".repeat(64);
        Files.copy(file(ITEM, 0, sha), root.resolve(other + "-" + ITEM + "-0-" + sha + ".vec"));
        assertThrows(PublicErrorException.class, () -> new VectorPartStore(root, other).read(ITEM, 0, sha, ids));
    }

    @Test void concurrentAttemptsOnlyPublishCompleteImmutableFiles() throws Exception {
        var start = new CountDownLatch(1);
        var rows = Map.of(7L, vector(17));
        try (var pool = Executors.newFixedThreadPool(4)) {
            var writes = java.util.stream.IntStream.range(0, 12).mapToObj(i -> pool.submit(() -> {
                assertTrue(start.await(5, TimeUnit.SECONDS));
                var sha = store.write(USER, 0, rows);
                assertArrayEquals(rows.get(7L), store.read(USER, 0, sha, List.of(7L)).get(7L));
                return sha;
            })).toList();
            start.countDown();
            String sha = writes.getFirst().get(10, TimeUnit.SECONDS);
            for (var result : writes) assertEquals(sha, result.get(10, TimeUnit.SECONDS));
            try (var files = Files.list(root)) {
                assertEquals(List.of(file(USER, 0, sha)), files.toList());
            }
            assertNotEquals(sha, store.write(USER, 0, Map.of(7L, vector(18))));
            assertArrayEquals(rows.get(7L), store.read(USER, 0, sha, List.of(7L)).get(7L));
        }
    }

    @Test void tamperedBlobCannotBeRepairedByImplicitOverwrite() throws Exception {
        var rows = Map.of(42L, vector(0));
        var sha = store.write(USER, 0, rows);
        Path target = file(USER, 0, sha);
        var bytes = Files.readAllBytes(target);
        bytes[bytes.length - 1] ^= 1;
        Files.write(target, bytes);
        assertThrows(PublicErrorException.class, () -> store.read(USER, 0, sha, List.of(42L)));
        assertThrows(PublicErrorException.class, () -> store.write(USER, 0, rows));
        assertArrayEquals(bytes, Files.readAllBytes(target));
        // 使用损坏数据的真实摘要，仍必须拒绝非有限向量、非单位向量及多余字节。
        for (float value : new float[]{Float.NaN, Float.POSITIVE_INFINITY, 1}) {
            ByteBuffer.wrap(bytes).putFloat(bytes.length - Float.BYTES, value);
            var bad = JobRunService.hash(bytes);
            Files.write(file(USER, 0, bad), bytes);
            assertThrows(PublicErrorException.class, () -> store.read(USER, 0, bad, List.of(42L)));
        }
        Files.write(target, new byte[1], java.nio.file.StandardOpenOption.APPEND);
        assertThrows(PublicErrorException.class, () -> store.read(USER, 0, sha, List.of(42L)));
    }

    @Test void invalidLocationsAndLinksCannotEscapeTheStore() throws Exception {
        var rows = Map.of(1L, vector(0));
        assertThrows(PublicErrorException.class, () -> new VectorPartStore(root, "../outside"));
        assertThrows(PublicErrorException.class, () -> new VectorPartStore(root.resolve(".."), PLAN));
        assertThrows(PublicErrorException.class, () -> store.write("../USER_VECTOR", 0, rows));
        assertThrows(PublicErrorException.class, () -> store.write(ITEM, 1024, rows));
        assertThrows(PublicErrorException.class, () -> store.read(USER, 0, "../outside", List.of(1L)));
        var link = Files.createSymbolicLink(root.resolve("alias"), root);
        assertThrows(PublicErrorException.class, () -> new VectorPartStore(link, PLAN));
        var sha = store.write(USER, 0, rows);
        var file = file(USER, 0, sha);
        var moved = Files.move(file, root.resolve("other"));
        Files.createSymbolicLink(file, moved);
        assertThrows(PublicErrorException.class, () -> store.read(USER, 0, sha, List.of(1L)));
        assertThrows(PublicErrorException.class, () -> store.write(USER, 0, rows));
        assertEquals(sha, JobRunService.hash(Files.readAllBytes(moved)));
    }

    @Test void rowLimitsDimensionsAndNormAreEnforcedBeforePublication() throws Exception {
        assertThrows(PublicErrorException.class, () -> store.write(ITEM, 0, Map.of()));
        assertThrows(PublicErrorException.class, () -> store.write(ITEM, 0, Map.of(0L, vector(0))));
        for (float[] row : List.of(new float[32], new float[768], vector(0))) {
            if (row[0] == 1) row[0] = Float.NaN;
            var failure = assertThrows(PublicErrorException.class, () -> store.write(ITEM, 0, Map.of(1L, row)));
            assertEquals(ErrorCode.JOB_INPUT_INVALID, failure.errorCode());
        }
        var full = new LinkedHashMap<Long, float[]>();
        for (int i = 1; i <= 128; i++) full.put((long) i, vector(i));
        var sha = store.write(USER, 1023, full);
        assertEquals(128, store.read(USER, 1023, sha, List.copyOf(full.keySet())).size());
        full.put(129L, vector(129));
        assertThrows(PublicErrorException.class, () -> store.write(USER, 1023, full));
    }
}
