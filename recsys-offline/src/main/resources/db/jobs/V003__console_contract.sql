-- 仅授予控制台 jobs_api_v1 视图的受限读和命令投递列的 INSERT，不授予运行账内部表更新权。
CREATE SCHEMA jobs_api_v1;
COMMENT ON SCHEMA jobs_api_v1 IS '离线与控制台的受限交接契约';

ALTER TABLE jobs_v1.plan ADD UNIQUE (scope, plan_id);
CREATE TABLE jobs_api_v1.job_command (
    scope text NOT NULL,
    command_id uuid NOT NULL,
    actor text NOT NULL CHECK (length(actor) BETWEEN 1 AND 256),
    action text NOT NULL CHECK (action IN ('VALIDATE','RUN','RESUME','CANCEL')),
    plan_id text NOT NULL,
    requested_run uuid,
    expected_version bigint NOT NULL CHECK (expected_version>=0),
    fingerprint text NOT NULL CHECK (fingerprint ~ '^[0-9a-f]{64}$'),
    state text NOT NULL DEFAULT 'ACCEPTED' CHECK (state IN ('ACCEPTED','RUNNING','SUCCEEDED','REJECTED','PAUSED')),
    version bigint NOT NULL DEFAULT 1,
    token uuid,
    lease_until timestamptz,
    result_run uuid,
    reason_code text,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    updated_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (scope,command_id),
    FOREIGN KEY (scope,plan_id) REFERENCES jobs_v1.plan(scope,plan_id),
    CHECK ((action IN ('VALIDATE','RUN') AND expected_version=0 AND requested_run IS NULL) OR (action IN ('RESUME','CANCEL') AND expected_version>0 AND requested_run IS NOT NULL)),
    CHECK ((state='RUNNING')=(lease_until IS NOT NULL AND token IS NOT NULL))
);
COMMENT ON TABLE jobs_api_v1.job_command IS '按范围和请求编号幂等投递。控制台只能写入意图列，执行端更新处理结果';
COMMENT ON COLUMN jobs_api_v1.job_command.scope IS '来自部署的组织范围';
COMMENT ON COLUMN jobs_api_v1.job_command.command_id IS '调用方保存的稳定命令号';
COMMENT ON COLUMN jobs_api_v1.job_command.actor IS '通过动作授权的提交者';
COMMENT ON COLUMN jobs_api_v1.job_command.action IS '受限动作';
COMMENT ON COLUMN jobs_api_v1.job_command.plan_id IS '已登记的计划，不接受命令行、路径或地址';
COMMENT ON COLUMN jobs_api_v1.job_command.requested_run IS '续办或取消时冻结的原运行号';
COMMENT ON COLUMN jobs_api_v1.job_command.expected_version IS '客户端最后读取的运行版本';
COMMENT ON COLUMN jobs_api_v1.job_command.fingerprint IS '规范意图摘要';
COMMENT ON COLUMN jobs_api_v1.job_command.state IS '可靠受理、执行与终态分开';
COMMENT ON COLUMN jobs_api_v1.job_command.version IS '回执变更序号';
COMMENT ON COLUMN jobs_api_v1.job_command.token IS '当前命令处理令牌，独立于运行租约';
COMMENT ON COLUMN jobs_api_v1.job_command.lease_until IS '允许重新领取的数据库时刻';
COMMENT ON COLUMN jobs_api_v1.job_command.result_run IS '执行后的运行引用';
COMMENT ON COLUMN jobs_api_v1.job_command.reason_code IS '固定原因码';
COMMENT ON COLUMN jobs_api_v1.job_command.created_at IS '接受时间';
COMMENT ON COLUMN jobs_api_v1.job_command.updated_at IS '最后处理时间';

CREATE TABLE jobs_api_v1.job_access (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    scope text NOT NULL,
    actor text NOT NULL,
    operation text NOT NULL,
    resource text NOT NULL,
    observed_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
COMMENT ON TABLE jobs_api_v1.job_access IS '运维查询和授权提交的审计引用，不保留原始报文';
COMMENT ON COLUMN jobs_api_v1.job_access.id IS '流水号';
COMMENT ON COLUMN jobs_api_v1.job_access.scope IS '组织范围';
COMMENT ON COLUMN jobs_api_v1.job_access.actor IS '管理主体';
COMMENT ON COLUMN jobs_api_v1.job_access.operation IS '操作编码';
COMMENT ON COLUMN jobs_api_v1.job_access.resource IS '白名单管线、运行或命令引用';
COMMENT ON COLUMN jobs_api_v1.job_access.observed_at IS '数据库记录时间';

CREATE INDEX job_inbox ON jobs_api_v1.job_command(scope,created_at,command_id) WHERE state IN ('ACCEPTED','RUNNING');
CREATE INDEX job_receipts ON jobs_api_v1.job_command(scope,actor,created_at DESC,command_id DESC);
CREATE INDEX job_validated ON jobs_api_v1.job_command(scope,actor,plan_id) WHERE action='VALIDATE' AND state='SUCCEEDED';
CREATE VIEW jobs_api_v1.plans AS
SELECT p.scope,p.pipeline,p.business_window,p.dataset_id,p.input_digest,p.revision,p.plan_id,p.created_at,
       j.run_id,j.state,j.version FROM jobs_v1.plan p LEFT JOIN jobs_v1.job_run j USING(plan_id);
CREATE VIEW jobs_api_v1.runs AS
SELECT p.scope,p.pipeline,p.business_window,p.dataset_id,p.input_digest,p.revision,j.plan_id,j.run_id,j.version,
       j.state,j.failure_code,j.created_at,j.finished_at,j.fence,j.lease_until,
       g.base_ready,array_to_string(g.blocked,',') AS blocked
  FROM jobs_v1.plan p JOIN jobs_v1.job_run j USING(plan_id)
  LEFT JOIN jobs_v1.quality_gate g USING(run_id);
CREATE VIEW jobs_api_v1.steps AS
SELECT p.scope,s.run_id,s.step,s.ordinal,s.parts,s.committed,s.state,s.updated_at,
       (SELECT digest FROM jobs_v1.job_checkpoint c WHERE c.run_id=s.run_id AND c.step=s.step
         ORDER BY part DESC LIMIT 1) AS checkpoint_ref
  FROM jobs_v1.job_step s JOIN jobs_v1.job_run j USING(run_id) JOIN jobs_v1.plan p USING(plan_id);
CREATE VIEW jobs_api_v1.attempts AS
SELECT p.scope,a.run_id,a.fence,a.trigger_ref,a.trace_id,a.state,a.failure_code,a.started_at,a.finished_at
  FROM jobs_v1.job_attempt a JOIN jobs_v1.job_run j USING(run_id) JOIN jobs_v1.plan p USING(plan_id);
CREATE VIEW jobs_api_v1.metrics AS
SELECT r.scope,r.target,r.policy,m.*,
       CASE WHEN h.run_id=m.run_id THEN (h.is_open OR m.current_status!='PASSED') END AS alarm,
       (SELECT event FROM jobs_v1.quality_alert a WHERE a.run_id=m.run_id AND a.metric=m.metric
         AND a.strategy=m.strategy ORDER BY a.event_id DESC LIMIT 1) AS transition
  FROM jobs_v1.quality_current m JOIN jobs_v1.quality_report r USING(run_id)
  LEFT JOIN jobs_v1.quality_head h ON h.scope=r.scope AND h.target=r.target AND h.metric=m.metric AND h.strategy=m.strategy;
