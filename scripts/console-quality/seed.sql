-- 只在 JobConsolePostgresTest 新建的容器中执行。
CREATE TABLE eval_report(name text PRIMARY KEY, category text, ts text, size_bytes bigint, created_at timestamptz, columns_json jsonb, rows_json jsonb);
COMMENT ON TABLE eval_report IS '隔离巡检样例';
COMMENT ON COLUMN eval_report.name IS '文件名';
COMMENT ON COLUMN eval_report.category IS '类别';
COMMENT ON COLUMN eval_report.ts IS '文件版本';
COMMENT ON COLUMN eval_report.size_bytes IS '大小';
COMMENT ON COLUMN eval_report.created_at IS '生成时间';
COMMENT ON COLUMN eval_report.columns_json IS '表头';
COMMENT ON COLUMN eval_report.rows_json IS '检查记录';
INSERT INTO eval_report VALUES('data-quality-lab.csv','data-quality','lab',NULL,now(),'["metric","value"]',
'[["rule_version","behavior-v1"],["sample_count","200"],["missing_count","2"],["duplicate_count","0"],["cutoff_ms","1798761600000"],["check_embedding_status","FAILED"],["check_category_status","NO_DATA"],["breaches","0"]]');
INSERT INTO jobs_v1.job_run(run_id,plan_id,state,version,failure_code,finished_at)
VALUES ('10000000-0000-4000-8000-000000000001',repeat('a',64),'FAILED',2,'JOB_EXECUTION_FAILED',now()),
       ('10000000-0000-4000-8000-000000000002',repeat('2',64),'SUCCEEDED',3,NULL,now());
INSERT INTO jobs_v1.job_step(run_id,step,ordinal,parts,state) VALUES('10000000-0000-4000-8000-000000000001','FEATURES',1,1,'FAILED');
INSERT INTO jobs_v1.quality_report VALUES('10000000-0000-4000-8000-000000000002','a','lab','release-v1',1577836800,2,'f1',repeat('b',64),'none','none',repeat('c',64),'none',1,now());
INSERT INTO jobs_v1.quality_metric SELECT run_id,'COVERAGE','ALL','FEATURES',1577836800,1577836860,5,10,'MIN',0.95,true,'BREACHED' FROM jobs_v1.quality_report;
INSERT INTO jobs_v1.quality_head SELECT scope,target,'COVERAGE','ALL',run_id,business_window,revision,true,true FROM jobs_v1.quality_report;
INSERT INTO jobs_v1.quality_alert(run_id,metric,strategy,event) SELECT run_id,metric,strategy,'OPEN' FROM jobs_v1.quality_metric;
INSERT INTO obs_signal_cursor VALUES('a','data-quality',-1);
INSERT INTO obs_duty VALUES('a','data-quality','oncall','actor','隔离值班员');
INSERT INTO obs_incident VALUES('a','quality-1','data-quality','data-quality','ERROR','OPEN',
 (extract(epoch FROM now())::bigint-30)*1000,(extract(epoch FROM now())::bigint-10)*1000,NULL,NULL,'v1');
INSERT INTO obs_timeline(scope,incident_id,at_ms,action,actor_label) SELECT scope,incident_id,opened_at,'OPEN','巡检' FROM obs_incident;
