package com.recsys.offline;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.DatasetCfParts.Score;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.*;

/** 协同过滤片只保存目标编号与按排名排列的物品得分。空行显式编码，避免把漏算当成无候选。 */
final class CfPartStore {
    private static final int FORMAT = 0x43463031; // CF01，大端长整型编号与双精度得分
    private static final int HEADER = 32 + 4 * Integer.BYTES;
    private static final int LIMIT = 128;
    private static final int TOP = 50;
    private final BuildPartFiles files;
    private final String plan;

    CfPartStore(Path root, String plan) throws IOException {
        this.files = new BuildPartFiles(root, plan, BuildPartFiles.Kind.CF);
        this.plan = plan;
    }

    /** 固定行序和排名，不依赖哈希表遍历顺序。 */
    String write(String step, int part, Map<Long, List<Score>> rows) throws IOException {
        check(rows != null && !rows.isEmpty() && rows.size() <= LIMIT);
        var buffer = ByteBuffer.allocate(maxSize(rows.size()));
        buffer.put(header(step, part, rows.size()));
        new TreeMap<>(rows).forEach((id, scores) -> {
            validate(step, id, scores);
            buffer.putLong(id).putInt(scores.size());
            for (var score : scores) buffer.putLong(score.id()).putDouble(score.score());
        });
        return files.write(step, part, Arrays.copyOf(buffer.array(), buffer.position()));
    }

    /** 文件摘要之外再核对归属、目标集合、候选唯一性和排序。 */
    Map<Long, List<Score>> read(String step, int part, String sha, List<Long> expectedIds) throws IOException {
        check(expectedIds != null && !expectedIds.isEmpty() && expectedIds.size() <= LIMIT);
        byte[] bytes = files.read(step, part, sha, maxSize(expectedIds.size()));
        check(bytes.length >= HEADER && Arrays.equals(Arrays.copyOf(bytes, HEADER), header(step, part, expectedIds.size())));
        var in = ByteBuffer.wrap(bytes).position(HEADER);
        var result = new LinkedHashMap<Long, List<Score>>();
        long previous = 0;
        for (long expected : expectedIds) {
            check(in.remaining() >= Long.BYTES + Integer.BYTES && expected > previous && in.getLong() == expected);
            int count = in.getInt();
            check(count >= 0 && count <= TOP && in.remaining() >= count * (Long.BYTES + Double.BYTES));
            var scores = new ArrayList<Score>(count);
            for (int i = 0; i < count; i++) scores.add(new Score(in.getLong(), in.getDouble()));
            validate(step, expected, scores);
            result.put(expected, List.copyOf(scores));
            previous = expected;
        }
        check(!in.hasRemaining());
        return result;
    }

    private byte[] header(String step, int part, int size) {
        return ByteBuffer.allocate(HEADER).putInt(FORMAT).put(HexFormat.of().parseHex(plan))
                .putInt("ITEM_CF".equals(step) ? 1 : 2).putInt(part).putInt(size).array();
    }

    private static int maxSize(int rows) {
        return HEADER + rows * (Long.BYTES + Integer.BYTES + TOP * (Long.BYTES + Double.BYTES));
    }

    private static void validate(String step, long id, List<Score> scores) {
        check(id > 0 && scores != null && scores.size() <= TOP);
        var ids = new HashSet<Long>();
        Score previous = null;
        for (var score : scores) {
            check(score != null && score.id() > 0 && ids.add(score.id())
                    && Double.isFinite(score.score()) && score.score() > 0);
            // 用户和物品的编号空间独立，只有物品相似表禁止行号与候选号相同。
            check(!"ITEM_CF".equals(step) || score.id() != id);
            check(previous == null || previous.score() > score.score()
                    || previous.score() == score.score() && previous.id() < score.id());
            previous = score;
        }
    }

    private static void check(boolean valid) {
        if (!valid) throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID);
    }
}
