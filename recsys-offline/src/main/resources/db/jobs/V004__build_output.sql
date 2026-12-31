-- 仅启用两项只读来源核验，完整构建管线尚未开放。
ALTER TABLE jobs_v1.plan DROP CONSTRAINT plan_pipeline_check;
ALTER TABLE jobs_v1.plan ADD CONSTRAINT plan_pipeline_check
    CHECK (pipeline IN ('RELEASE_AUDIT','DATASET_CHECK'));

CREATE TABLE jobs_v1.build_output (
    run_id uuid PRIMARY KEY REFERENCES jobs_v1.job_run(run_id),
    scope text NOT NULL CHECK (scope ~ '^[a-zA-Z0-9_-]{1,48}$'),
    target text NOT NULL CHECK (target='DATASET_CHECK'),
    manifest_sha text NOT NULL CHECK (manifest_sha ~ '^[a-f0-9]{64}$'),
    part_count integer NOT NULL CHECK (part_count BETWEEN 2 AND 2048),
    rows_count bigint NOT NULL CHECK (rows_count > 0),
    published_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
COMMENT ON TABLE jobs_v1.build_output IS '冻结数据核验的有序检查点清单，和运行成功同事务提交';
COMMENT ON COLUMN jobs_v1.build_output.run_id IS '原运行编号，每次运行只提交一次';
COMMENT ON COLUMN jobs_v1.build_output.scope IS '计划的授权范围';
COMMENT ON COLUMN jobs_v1.build_output.target IS '已完成的核验类型，不代表模型获准上线';
COMMENT ON COLUMN jobs_v1.build_output.manifest_sha IS '按步骤和分区顺序汇总的清单摘要';
COMMENT ON COLUMN jobs_v1.build_output.part_count IS '已验证的检查点数量';
COMMENT ON COLUMN jobs_v1.build_output.rows_count IS '核验的影片与评分总行数';
COMMENT ON COLUMN jobs_v1.build_output.published_at IS '数据库记录的清单提交时间';
CREATE INDEX build_output_latest ON jobs_v1.build_output(scope,target,published_at DESC,run_id);

-- 原命令契约仅接受巡检，不能通过猜测计划编号把新任务交给旧 worker。
ALTER TABLE jobs_v1.plan ADD UNIQUE (scope,plan_id,pipeline);
ALTER TABLE jobs_api_v1.job_command ADD COLUMN pipeline text NOT NULL DEFAULT 'RELEASE_AUDIT'
    CHECK (pipeline='RELEASE_AUDIT');
COMMENT ON COLUMN jobs_api_v1.job_command.pipeline IS '当前控制台仅支持发布巡检';
ALTER TABLE jobs_api_v1.job_command ADD FOREIGN KEY (scope,plan_id,pipeline)
    REFERENCES jobs_v1.plan(scope,plan_id,pipeline);

CREATE OR REPLACE VIEW jobs_api_v1.plans AS
SELECT p.scope,p.pipeline,p.business_window,p.dataset_id,p.input_digest,p.revision,p.plan_id,p.created_at,
       j.run_id,j.state,j.version FROM jobs_v1.plan p LEFT JOIN jobs_v1.job_run j USING(plan_id) WHERE p.pipeline='RELEASE_AUDIT';
CREATE OR REPLACE VIEW jobs_api_v1.runs AS
SELECT p.scope,p.pipeline,p.business_window,p.dataset_id,p.input_digest,p.revision,j.plan_id,j.run_id,j.version,
       j.state,j.failure_code,j.created_at,j.finished_at,j.fence,j.lease_until,
       g.base_ready,array_to_string(g.blocked,',') AS blocked
  FROM jobs_v1.plan p JOIN jobs_v1.job_run j USING(plan_id)
  LEFT JOIN jobs_v1.quality_gate g USING(run_id) WHERE p.pipeline='RELEASE_AUDIT';
CREATE OR REPLACE VIEW jobs_api_v1.steps AS
SELECT p.scope,s.run_id,s.step,s.ordinal,s.parts,s.committed,s.state,s.updated_at,
       (SELECT digest FROM jobs_v1.job_checkpoint c WHERE c.run_id=s.run_id AND c.step=s.step
         ORDER BY part DESC LIMIT 1) AS checkpoint_ref
  FROM jobs_v1.job_step s JOIN jobs_v1.job_run j USING(run_id) JOIN jobs_v1.plan p USING(plan_id) WHERE p.pipeline='RELEASE_AUDIT';
CREATE OR REPLACE VIEW jobs_api_v1.attempts AS
SELECT p.scope,a.run_id,a.fence,a.trigger_ref,a.trace_id,a.state,a.failure_code,a.started_at,a.finished_at
  FROM jobs_v1.job_attempt a JOIN jobs_v1.job_run j USING(run_id) JOIN jobs_v1.plan p USING(plan_id) WHERE p.pipeline='RELEASE_AUDIT';

-- 只读交接只包含成功运行的摘要与数量，不暴露分片内容，也不授予任何新角色。
CREATE VIEW jobs_api_v1.build_outputs AS
SELECT p.scope,p.plan_id,p.dataset_id,r.run_id,o.target,o.manifest_sha,o.part_count,o.rows_count,o.published_at
FROM jobs_v1.build_output o JOIN jobs_v1.job_run r USING(run_id) JOIN jobs_v1.plan p USING(plan_id)
WHERE r.state='SUCCEEDED' AND p.scope=o.scope AND p.pipeline=o.target;
COMMENT ON VIEW jobs_api_v1.build_outputs IS '已成功完成的核验清单，不代表可投放版本';
