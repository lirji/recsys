package com.recsys.offline;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** 计划专用的本地向量分片。运行账只保存摘要，计算尝试不得替换已提交的同名文件。 */
final class VectorPartStore {
    private static final int FORMAT = 0x56454331; // VEC1，大端 IEEE 754 单精度
    private static final int DIM = 768;
    private static final int MAX_ROWS = 128;
    private static final int HEADER = 32 + 5 * Integer.BYTES;
    private final BuildPartFiles files;
    private final String planId;

    VectorPartStore(Path root, String planId) throws IOException {
        files = new BuildPartFiles(root, planId, BuildPartFiles.Kind.VECTOR);
        this.planId = planId;
    }

    /** 按实体编号升序编码，先完整落盘再硬链接发布。竞争者只能复用逐字节相同的产物。 */
    String write(String step, int part, Map<Long, float[]> rows) throws IOException {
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
        return files.write(step, part, buffer.array());
    }

    /** 先核对完整字节，再验证归属和实体集合。取回的向量仅属于本次读取。 */
    Map<Long, float[]> read(String step, int part, String sha, List<Long> expectedIds) throws IOException {
        check(expectedIds != null && !expectedIds.isEmpty() && expectedIds.size() <= MAX_ROWS);
        byte[] raw = files.read(step, part, sha, size(expectedIds.size()));
        check(raw.length == size(expectedIds.size()));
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

    private byte[] header(String step, int part, int count) {
        return ByteBuffer.allocate(HEADER).putInt(FORMAT).put(HexFormat.of().parseHex(planId))
                .putInt("ITEM_VECTOR".equals(step) ? 1 : 2).putInt(part).putInt(DIM).putInt(count).array();
    }

    private static int size(int count) {
        return HEADER + count * (Long.BYTES + DIM * Float.BYTES);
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
