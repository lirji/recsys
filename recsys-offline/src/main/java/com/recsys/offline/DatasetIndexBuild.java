package com.recsys.offline;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.persistence.mapper.jobs.JobRunMapper.Part;
import com.recsys.offline.persistence.mapper.jobs.JobRunMapper.Step;

import java.util.List;

/** 每次领取独享归并状态。IDF_DOC 只统计文档，全部片完成后才生成一份全局权重表。 */
record DatasetIndexBuild(DatasetSwingParts swing, DatasetHotParts hot, DatasetIdfParts idf,
                         IndexPartStore store) implements DatasetArtifact {
    private record Evidence(int schema, String partSha, int rows) {}

    @Override public List<Step> steps() {
        return List.of(swing.steps().getFirst(), new Step("HOT", hot.count()),
                new Step("IDF_DOC", idf.count()), new Step("IDF", 1));
    }

    @Override public long rows() { return swing.rows() + hot.rows() + idf.documents() + 1; }

    /** 只将回读一致的文件加入当前尝试。数据库检查点保存失败时不复用内存状态。 */
    @Override public String compute(String step, int part) throws Exception {
        String sha;
        switch (step) {
            case "SWING" -> {
                var values = swing.compute(part);
                sha = store.writeSwing(part, values);
                check(values.equals(store.swing(part, sha)));
            }
            case "HOT" -> {
                var values = hot.page(part);
                sha = store.writeHot(part, values);
                check(values.equals(store.hot(part, sha)));
            }
            case "IDF_DOC" -> {
                var slice = idf.compute(part);
                sha = store.writeDoc(part, slice);
                check(slice.equals(store.doc(part, sha)));
                idf.accept(part, slice);
            }
            case "IDF" -> {
                check(part == 0);
                var values = idf.finish();
                sha = store.writeIdf(values);
                check(values.equals(store.idf(sha)));
            }
            default -> throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
        }
        return ReleaseAuditPlan.JSON.writeValueAsString(new Evidence(4, sha, size(step, part)));
    }

    @Override public void restore(Part part) throws Exception { verify(part, true); }
    @Override public void verify(Part part) throws Exception { verify(part, false); }

    /** 接管与终态前都核对当前词典结果，防止跨版本拼接。只有接管才装入已提交的文档片。 */
    private void verify(Part saved, boolean restore) throws Exception {
        var evidence = ReleaseAuditPlan.JSON.readValue(saved.payload(), Evidence.class);
        int part = saved.part();
        check(evidence.schema() == 4 && evidence.rows() == size(saved.step(), part));
        String sha = evidence.partSha();
        switch (saved.step()) {
            case "SWING" -> check(List.copyOf(store.swing(part, sha).keySet()).equals(swing.ids(part)));
            case "HOT" -> check(hot.page(part).equals(store.hot(part, sha)));
            case "IDF_DOC" -> {
                var slice = store.doc(part, sha);
                check(slice.equals(idf.compute(part)));
                if (restore) idf.accept(part, slice);
            }
            case "IDF" -> check(idf.finish().equals(store.idf(sha)));
            default -> throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
        }
    }

    private int size(String step, int part) {
        return switch (step) {
            case "SWING" -> swing.ids(part).size();
            case "HOT" -> hot.page(part).size();
            case "IDF_DOC" -> idf.size(part);
            case "IDF" -> { check(part == 0); yield 1; }
            default -> throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
        };
    }

    private static void check(boolean valid) {
        if (!valid) throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID);
    }
}
