package com.recsys.offline;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.persistence.mapper.jobs.DatasetBuildMapper;
import com.recsys.offline.persistence.mapper.jobs.JobRunMapper.Part;
import com.recsys.offline.persistence.mapper.jobs.JobRunMapper.Plan;
import com.recsys.offline.persistence.mapper.jobs.JobRunMapper.Step;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

/** 分片证据本身就是产物。运行账保存有序检查点，不向文件系统导出评分或标题。 */
record DatasetBuildWork(Plan plan, DatasetCheckSource source, DatasetBuildMapper output,
                        long expectedRows) implements JobRunService.VerifiedWork {
    @Override public List<Step> steps() { return source.steps(); }

    @Override public String compute(String step, int part) throws Exception {
        return source.compute(step, part);
    }

    /** 已提交分片只能核对，不能在重领时改写旧证据。 */
    @Override public void verifySaved(Part part) throws Exception {
        if (!compute(part.step(), part.part()).equals(part.payload())) {
            throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID);
        }
    }

    /** 此处仅汇总已签名的分片，复用运行账核验租约、提交尝试和完成运行的同一事务。 */
    @Override public void publish(UUID runId, List<Part> parts, long now) {
        var manifest = new StringBuilder();
        long rows = 0;
        for (Part part : parts) {
            try {
                var count = ReleaseAuditPlan.JSON.readTree(part.payload()).path("rows");
                if (!count.isInt() || count.intValue() <= 0) throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID);
                rows += count.intValue();
            } catch (com.fasterxml.jackson.core.JsonProcessingException badPart) {
                throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID, badPart);
            }
            manifest.append(part.step()).append('|').append(part.part()).append('|').append(part.digest()).append('\n');
        }
        if (rows != expectedRows || parts.size() != steps().stream().mapToInt(Step::parts).sum()) {
            throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID);
        }
        String digest = JobRunService.hash(manifest.toString().getBytes(StandardCharsets.UTF_8));
        if (output.publish(runId, digest, parts.size(), rows) != 1) {
            throw new PublicErrorException(ErrorCode.JOB_EXECUTION_FAILED);
        }
    }
}
