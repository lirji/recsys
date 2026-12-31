package com.recsys.offline;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.embedding.LocalBgeEmbeddingClient;
import com.recsys.offline.persistence.mapper.jobs.JobRunMapper.Part;
import com.recsys.offline.persistence.mapper.jobs.JobRunMapper.Step;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 每次领取独享一份物品向量。画像只消费已经落盘并通过摘要校验的同版物品片。 */
final class DatasetVectorBuild implements DatasetArtifact {
    private final DatasetVectorParts parts;
    private final LocalBgeEmbeddingClient encoder;
    private final VectorPartStore store;
    private final String version;
    private final Map<Long, float[]> items = new HashMap<>();
    private record Evidence(int schema, String vectorVersion, String partSha, int rows) {}

    DatasetVectorBuild(DatasetVectorParts parts, LocalBgeEmbeddingClient encoder, VectorPartStore store, String version) {
        this.parts = parts;
        this.encoder = encoder;
        this.store = store;
        this.version = version;
    }

    @Override public List<Step> steps() { return parts.steps(); }
    @Override public long rows() { return parts.rows(); }

    /** 检查点只含稳定版本、摘要与行数，不记录实体编号或文件路径。 */
    @Override public String compute(String step, int part) throws Exception {
        var rows = "ITEM_VECTOR".equals(step) ? parts.items(part, encoder) : parts.users(part, items);
        String sha = store.write(step, part, rows);
        var evidence = new Evidence(2, version, sha, rows.size());
        remember(step, checked(step, part, evidence));
        return ReleaseAuditPlan.JSON.writeValueAsString(evidence);
    }

    /** 重领时读取原片，缺失和不匹配均停止，禁止重算覆盖。 */
    @Override public void restore(Part part) throws Exception { remember(part.step(), read(part)); }

    @Override public void verify(Part part) throws Exception { read(part); }

    private Map<Long, float[]> read(Part part) throws Exception {
        return checked(part.step(), part.part(), ReleaseAuditPlan.JSON.readValue(part.payload(), Evidence.class));
    }

    private Map<Long, float[]> checked(String step, int part, Evidence evidence) throws Exception {
        var ids = parts.ids(step, part);
        if (evidence.schema() != 2 || !version.equals(evidence.vectorVersion()) || ids.size() != evidence.rows()) {
            throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID);
        }
        return store.read(step, part, evidence.partSha(), ids);
    }

    private void remember(String step, Map<Long, float[]> rows) {
        if ("ITEM_VECTOR".equals(step)) items.putAll(rows);
    }
}
