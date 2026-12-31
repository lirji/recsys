-- 独立协同过滤构建只登记隔离产物，沿用原巡检和向量计划的可见范围。
ALTER TABLE jobs_v1.plan DROP CONSTRAINT plan_pipeline_check;
ALTER TABLE jobs_v1.plan ADD CONSTRAINT plan_pipeline_check
    CHECK (pipeline IN ('RELEASE_AUDIT','DATASET_CHECK','VECTOR_BUILD','CF_BUILD'));
ALTER TABLE jobs_v1.build_output DROP CONSTRAINT build_output_target_check;
ALTER TABLE jobs_v1.build_output ADD CONSTRAINT build_output_target_check
    CHECK (target IN ('DATASET_CHECK','VECTOR_BUILD','CF_BUILD'));
ALTER TABLE jobs_v1.build_output DROP CONSTRAINT build_output_part_count_check;
ALTER TABLE jobs_v1.build_output ADD CONSTRAINT build_output_part_count_check
    CHECK (part_count BETWEEN 2 AND CASE WHEN target='DATASET_CHECK' THEN 2048 ELSE 4096 END);
COMMENT ON COLUMN jobs_v1.build_output.target IS '来源核验、向量或协同过滤构建，不代表可上线版本';
COMMENT ON COLUMN jobs_v1.build_output.rows_count IS '所有步骤行数之和，协同过滤按目标计行并包含无候选行';
