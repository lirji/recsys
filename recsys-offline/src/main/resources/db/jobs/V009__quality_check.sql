-- 质量检查只登记三项冻结产物核验指标，不变更发布门禁、旧命令视图或授权。
ALTER TABLE jobs_v1.plan DROP CONSTRAINT plan_pipeline_check;
ALTER TABLE jobs_v1.plan ADD CONSTRAINT plan_pipeline_check
    CHECK (pipeline IN ('RELEASE_AUDIT','DATASET_CHECK','VECTOR_BUILD','CF_BUILD','INDEX_BUILD','SAMPLE_BUILD','QUALITY_CHECK'));
ALTER TABLE jobs_v1.build_output DROP CONSTRAINT build_output_target_check;
ALTER TABLE jobs_v1.build_output ADD CONSTRAINT build_output_target_check
    CHECK (target IN ('DATASET_CHECK','VECTOR_BUILD','CF_BUILD','INDEX_BUILD','SAMPLE_BUILD','QUALITY_CHECK'));
COMMENT ON COLUMN jobs_v1.build_output.target IS '来源核验、隔离构建或冻结产物质量检查，均不授予发布权';
