-- 增加隔离训练样本构建，保留其他管线原有的片数上限。
ALTER TABLE jobs_v1.plan DROP CONSTRAINT plan_pipeline_check;
ALTER TABLE jobs_v1.plan ADD CONSTRAINT plan_pipeline_check
    CHECK (pipeline IN ('RELEASE_AUDIT','DATASET_CHECK','VECTOR_BUILD','CF_BUILD','INDEX_BUILD','SAMPLE_BUILD'));
ALTER TABLE jobs_v1.build_output DROP CONSTRAINT build_output_target_check;
ALTER TABLE jobs_v1.build_output ADD CONSTRAINT build_output_target_check
    CHECK (target IN ('DATASET_CHECK','VECTOR_BUILD','CF_BUILD','INDEX_BUILD','SAMPLE_BUILD'));
ALTER TABLE jobs_v1.build_output DROP CONSTRAINT build_output_part_count_check;
ALTER TABLE jobs_v1.build_output ADD CONSTRAINT build_output_part_count_check
    CHECK (part_count BETWEEN 2 AND CASE target WHEN 'DATASET_CHECK' THEN 2048
        WHEN 'INDEX_BUILD' THEN 5121 WHEN 'SAMPLE_BUILD' THEN 5120 ELSE 4096 END);
COMMENT ON COLUMN jobs_v1.build_output.target IS '来源核验或隔离构建类型，训练样本成功不授予发布权';
COMMENT ON COLUMN jobs_v1.build_output.rows_count IS '各步骤处理行数之和，样本构建包含来源、时间点特征事件及两种样本行';
