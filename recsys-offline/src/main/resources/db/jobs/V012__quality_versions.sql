-- 仅向已有巡检读取角色追加同范围发布凭据。失败未发布时各列保持空值。
CREATE OR REPLACE VIEW jobs_api_v1.runs AS
SELECT p.scope,p.pipeline,p.business_window,p.dataset_id,p.input_digest,p.revision,j.plan_id,j.run_id,j.version,
       j.state,j.failure_code,j.created_at,j.finished_at,j.fence,j.lease_until,
       g.base_ready,array_to_string(g.blocked,',') AS blocked,
       q.feature_release,q.feature_sha,nullif(q.rank_sha,'none') AS rank_sha,q.recorded_at
  FROM jobs_v1.plan p JOIN jobs_v1.job_run j USING(plan_id)
  LEFT JOIN jobs_v1.quality_gate g USING(run_id)
  LEFT JOIN jobs_v1.quality_report q ON q.run_id=j.run_id AND q.scope=p.scope WHERE p.pipeline='RELEASE_AUDIT';
