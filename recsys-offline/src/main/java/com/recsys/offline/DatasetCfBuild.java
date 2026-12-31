package com.recsys.offline;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.persistence.mapper.jobs.JobRunMapper.Part;
import com.recsys.offline.persistence.mapper.jobs.JobRunMapper.Step;

import java.util.List;

/** 两种协同过滤共享冻结历史，各自的目标片独立计算，检查点不包含用户或物品编号。 */
record DatasetCfBuild(DatasetCfParts parts, CfPartStore store) implements DatasetArtifact {
    private record Evidence(int schema, String partSha, int rows) {}

    @Override public List<Step> steps() { return parts.steps(); }
    @Override public long rows() { return parts.rows(); }

    /** 回读已发布文件，确认编码前后的行和分数完全一致。 */
    @Override public String compute(String step, int part) throws Exception {
        var rows = parts.compute(step, part);
        var sha = store.write(step, part, rows);
        if (!rows.equals(store.read(step, part, sha, parts.ids(step, part)))) {
            throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID);
        }
        return ReleaseAuditPlan.JSON.writeValueAsString(new Evidence(3, sha, rows.size()));
    }

    /** 已提交片只能验证，缺失时禁止以重算的新文件替换原证据。 */
    @Override public void verify(Part part) throws Exception {
        var evidence = ReleaseAuditPlan.JSON.readValue(part.payload(), Evidence.class);
        var ids = parts.ids(part.step(), part.part());
        if (evidence.schema() != 3 || ids.size() != evidence.rows()) {
            throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID);
        }
        store.read(part.step(), part.part(), evidence.partSha(), ids);
    }
}
