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

/** 运行账保存有序检查点。向量文件独立存放，不向文件系统导出评分或标题。 */
record DatasetBuildWork(Plan plan, DatasetCheckSource source, DatasetBuildMapper output,
                        DatasetVectorBuild vectors) implements JobRunService.VerifiedWork {
    @Override public List<Step> steps() {
        if (vectors == null) return source.steps();
        var all = new java.util.ArrayList<>(source.steps());
        all.addAll(vectors.parts().steps());
        return List.copyOf(all);
    }

    @Override public String compute(String step, int part) throws Exception {
        if (vectors != null && vectors.accepts(step)) return vectors.compute(step, part);
        return source.compute(step, part);
    }

    /** 已提交分片只能核对，不能在重领时改写旧证据。 */
    @Override public void verifySaved(Part part) throws Exception {
        if (vectors != null && vectors.accepts(part.step())) {
            vectors.restore(part);
            return;
        }
        if (!compute(part.step(), part.part()).equals(part.payload())) {
            throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID);
        }
    }

    /** 预防先写入的片在后续长耗时计算期间丢失或漂移。 */
    @Override public void verifyOutput(List<Part> parts) throws Exception {
        if (vectors != null) {
            for (var part : parts) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                if (vectors.accepts(part.step())) vectors.verify(part);
            }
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
        long expectedRows = source.rows() + (vectors == null ? 0 : vectors.parts().rows());
        if (rows != expectedRows || parts.size() != steps().stream().mapToInt(Step::parts).sum()) {
            throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID);
        }
        String digest = JobRunService.hash(manifest.toString().getBytes(StandardCharsets.UTF_8));
        if (output.publish(runId, digest, parts.size(), rows) != 1) {
            throw new PublicErrorException(ErrorCode.JOB_EXECUTION_FAILED);
        }
    }
}
