package com.recsys.offline;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.WRITE;

/** 计划专用的本地向量分片。运行账只保存摘要，计算尝试不得替换已提交的同名文件。 */
final class VectorPartStore {
    private static final int FORMAT = 0x56454331; // VEC1，大端 IEEE 754 单精度
    private static final int DIM = 768;
    private static final int MAX_ROWS = 128;
    private static final int HEADER = 32 + 5 * Integer.BYTES;
    private final Path root;
    private final String planId;

    /** 目录由部署端预先分配，不能从计划文件传入任意路径。 */
    VectorPartStore(Path root, String planId) throws IOException {
        if (root == null || !root.isAbsolute() || !root.normalize().equals(root)
                || !Files.isDirectory(root, NOFOLLOW_LINKS) || !root.toRealPath().equals(root) || !digest(planId)) {
            throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
        }
        this.root = root;
        this.planId = planId;
    }

    /** 按实体编号升序编码，先完整落盘再硬链接发布。竞争者只能复用逐字节相同的产物。 */
    String write(String step, int part, Map<Long, float[]> rows) throws IOException {
        String prefix = prefix(step, part);
        check(rows != null && !rows.isEmpty() && rows.size() <= MAX_ROWS);
        var sorted = new TreeMap<Long, float[]>();
        rows.forEach((id, vector) -> {
            check(id != null && id > 0 && vector != null && vector.length == DIM);
            sorted.put(id, vector.clone());
        });
        var buffer = ByteBuffer.allocate(size(sorted.size()));
        buffer.put(header(step, part, sorted.size()));
        sorted.forEach((id, vector) -> {
            validate(vector);
            buffer.putLong(id);
            for (float value : vector) buffer.putFloat(value);
        });
        String sha = JobRunService.hash(buffer.array());
        Path target = root.resolve(prefix + sha + ".vec");
        Path temp = Files.createTempFile(root, "." + prefix, ".tmp");
        try {
            try (var out = FileChannel.open(temp, WRITE, NOFOLLOW_LINKS)) {
                buffer.flip();
                while (buffer.hasRemaining()) out.write(buffer);
                out.force(true);
            }
            try {
                Files.createLink(target, temp);
            } catch (FileAlreadyExistsException exists) {
                check(Arrays.equals(buffer.array(), bytes(target, buffer.capacity())));
            }
        } finally {
            Files.deleteIfExists(temp);
        }
        return sha;
    }

    /** 先核对完整字节，再验证归属和实体集合。取回的向量仅属于本次读取。 */
    Map<Long, float[]> read(String step, int part, String sha, List<Long> expectedIds) throws IOException {
        String prefix = prefix(step, part);
        check(digest(sha) && expectedIds != null && !expectedIds.isEmpty() && expectedIds.size() <= MAX_ROWS);
        byte[] raw = bytes(root.resolve(prefix + sha + ".vec"), size(expectedIds.size()));
        check(JobRunService.hash(raw).equals(sha));
        var in = ByteBuffer.wrap(raw);
        byte[] actualHeader = new byte[HEADER];
        in.get(actualHeader);
        check(Arrays.equals(actualHeader, header(step, part, expectedIds.size())));
        var rows = new LinkedHashMap<Long, float[]>();
        long previous = 0;
        for (Long expected : expectedIds) {
            long id = in.getLong();
            check(id > previous && expected != null && id == expected);
            var vector = new float[DIM];
            for (int i = 0; i < DIM; i++) vector[i] = in.getFloat();
            validate(vector);
            rows.put(id, vector);
            previous = id;
        }
        return rows;
    }

    /** 平铺在同一受控目录内，避免拼接任何用户标识或可变子目录。 */
    private String prefix(String step, int part) throws IOException {
        if (!("ITEM_VECTOR".equals(step) || "USER_VECTOR".equals(step)) || part < 0 || part >= 1024) {
            throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
        }
        check(Files.isDirectory(root, NOFOLLOW_LINKS) && root.toRealPath().equals(root));
        return planId + "-" + step + "-" + part + "-";
    }

    private byte[] header(String step, int part, int count) {
        return ByteBuffer.allocate(HEADER).putInt(FORMAT).put(HexFormat.of().parseHex(planId))
                .putInt("ITEM_VECTOR".equals(step) ? 1 : 2).putInt(part).putInt(DIM).putInt(count).array();
    }

    private static int size(int count) {
        return HEADER + count * (Long.BYTES + DIM * Float.BYTES);
    }

    /** 不跟随链接，严格限定读取上限，同时拒绝截断和附加字节。 */
    private static byte[] bytes(Path file, int length) throws IOException {
        check(Files.isRegularFile(file, NOFOLLOW_LINKS));
        try (var in = Files.newInputStream(file, NOFOLLOW_LINKS)) {
            var raw = in.readNBytes(length + 1);
            check(raw.length == length);
            return raw;
        }
    }

    private static boolean digest(String value) {
        return value != null && value.matches("[0-9a-f]{64}");
    }

    private static void validate(float[] vector) {
        double norm = 0;
        for (float x : vector) norm += (double) x * x;
        check(Double.isFinite(norm) && Math.abs(Math.sqrt(norm) - 1) <= 0.001);
    }

    private static void check(boolean valid) {
        if (!valid) throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID);
    }
}
