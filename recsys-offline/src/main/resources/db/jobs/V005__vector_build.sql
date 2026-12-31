-- 仅加入独立向量构建，不修改发布巡检、旧命令投递或任何在线向量表。
ALTER TABLE jobs_v1.plan DROP CONSTRAINT plan_pipeline_check;
ALTER TABLE jobs_v1.plan ADD CONSTRAINT plan_pipeline_check
    CHECK (pipeline IN ('RELEASE_AUDIT','DATASET_CHECK','VECTOR_BUILD'));
ALTER TABLE jobs_v1.build_output DROP CONSTRAINT build_output_target_check;
ALTER TABLE jobs_v1.build_output ADD CONSTRAINT build_output_target_check
    CHECK (target IN ('DATASET_CHECK','VECTOR_BUILD'));
ALTER TABLE jobs_v1.build_output DROP CONSTRAINT build_output_part_count_check;
ALTER TABLE jobs_v1.build_output ADD CONSTRAINT build_output_part_count_check
    CHECK (part_count BETWEEN 2 AND CASE WHEN target='VECTOR_BUILD' THEN 4096 ELSE 2048 END);
COMMENT ON COLUMN jobs_v1.build_output.target IS '核验或隔离向量构建类型，均不代表可上线版本';
COMMENT ON COLUMN jobs_v1.build_output.rows_count IS '所有步骤处理行数之和，向量构建含两项来源核验行数';
