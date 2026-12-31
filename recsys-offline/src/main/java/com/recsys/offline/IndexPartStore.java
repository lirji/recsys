package com.recsys.offline;

import com.fasterxml.jackson.databind.SerializationFeature;
import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.DatasetCfParts.Score;
import com.recsys.offline.DatasetIdfParts.Slice;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** 索引片按固定字段和键序编码。文件可包含词条，运行账仅保存摘要和计数。 */
final class IndexPartStore {
    private static final int MAX_BYTES = 8 * 1024 * 1024;
    private final BuildPartFiles files;
    private final String plan;

    private record Envelope<T>(int format, String plan, String step, int part, T content) {}
    private record Swing(Map<Long, List<Score>> rows) {}
    private record Hot(List<Score> rows) {}

    IndexPartStore(Path root, String plan) throws IOException {
        files = new BuildPartFiles(root, plan, BuildPartFiles.Kind.INDEX);
        this.plan = plan;
    }

    String writeSwing(int part, Map<Long, List<Score>> rows) throws IOException {
        return write("SWING", part, new Swing(rows));
    }

    String writeHot(int part, List<Score> rows) throws IOException {
        return write("HOT", part, new Hot(rows));
    }

    String writeDoc(int part, Slice slice) throws IOException { return write("IDF_DOC", part, slice); }
    String writeIdf(IdfJob.IdfSnapshot snapshot) throws IOException { return write("IDF", 0, snapshot); }

    Map<Long, List<Score>> swing(int part, String sha) throws IOException {
        return read("SWING", part, sha, Swing.class).rows();
    }

    List<Score> hot(int part, String sha) throws IOException { return read("HOT", part, sha, Hot.class).rows(); }
    Slice doc(int part, String sha) throws IOException { return read("IDF_DOC", part, sha, Slice.class); }
    IdfJob.IdfSnapshot idf(String sha) throws IOException { return read("IDF", 0, sha, IdfJob.IdfSnapshot.class); }

    /** 避免 Map 迭代顺序改变重算文件的摘要。 */
    private String write(String step, int part, Object content) throws IOException {
        byte[] bytes = ReleaseAuditPlan.JSON.writer(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                .writeValueAsBytes(new Envelope<>(1, plan, step, part, content));
        check(bytes.length <= MAX_BYTES);
        return files.write(step, part, bytes);
    }

    /** 先核对文件摘要，再核对格式与归属，避免相同形状的片被混用。 */
    private <T> T read(String step, int part, String sha, Class<T> type) throws IOException {
        byte[] bytes = files.read(step, part, sha, MAX_BYTES);
        var json = ReleaseAuditPlan.JSON;
        Envelope<T> value = json.readValue(bytes, json.getTypeFactory().constructParametricType(Envelope.class, type));
        check(value.format() == 1 && plan.equals(value.plan()) && step.equals(value.step()) && part == value.part());
        return value.content();
    }

    private static void check(boolean valid) {
        if (!valid) throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID);
    }
}
