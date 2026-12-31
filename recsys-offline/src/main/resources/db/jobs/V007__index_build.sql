-- 只扩展冻结构建清单。保持旧计划的片数限制和巡检视图权限。
ALTER TABLE jobs_v1.plan DROP CONSTRAINT plan_pipeline_check;
ALTER TABLE jobs_v1.plan ADD CONSTRAINT plan_pipeline_check
    CHECK (pipeline IN ('RELEASE_AUDIT','DATASET_CHECK','VECTOR_BUILD','CF_BUILD','INDEX_BUILD'));
ALTER TABLE jobs_v1.build_output DROP CONSTRAINT build_output_target_check;
ALTER TABLE jobs_v1.build_output ADD CONSTRAINT build_output_target_check
    CHECK (target IN ('DATASET_CHECK','VECTOR_BUILD','CF_BUILD','INDEX_BUILD'));
ALTER TABLE jobs_v1.build_output DROP CONSTRAINT build_output_part_count_check;
ALTER TABLE jobs_v1.build_output ADD CONSTRAINT build_output_part_count_check
    CHECK (part_count BETWEEN 2 AND CASE target WHEN 'DATASET_CHECK' THEN 2048
        WHEN 'INDEX_BUILD' THEN 5121 ELSE 4096 END);
COMMENT ON COLUMN jobs_v1.build_output.target IS '来源核验、向量、协同过滤或索引构建，不代表可上线版本';
COMMENT ON COLUMN jobs_v1.build_output.rows_count IS '所有步骤行数之和，含空候选目标、文档行及单份全局 IDF 快照';
