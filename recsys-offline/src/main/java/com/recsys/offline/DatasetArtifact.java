package com.recsys.offline;

import com.recsys.offline.persistence.mapper.jobs.JobRunMapper.Part;
import com.recsys.offline.persistence.mapper.jobs.JobRunMapper.Step;

import java.util.List;

/** 冻结来源核验之后的文件产物。接管时可恢复依赖，终态前只读复核。 */
interface DatasetArtifact {
    List<Step> steps();
    long rows();
    default boolean accepts(String name) {
        return steps().stream().anyMatch(step -> step.step().equals(name));
    }
    String compute(String step, int part) throws Exception;
    void verify(Part part) throws Exception;
    default void restore(Part part) throws Exception { verify(part); }
}
