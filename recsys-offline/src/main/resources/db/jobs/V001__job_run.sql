CREATE SCHEMA jobs_v1;
COMMENT ON SCHEMA jobs_v1 IS '离线执行器所有的版本化运行账，控制台只读投影并投递受限命令';

CREATE TABLE jobs_v1.plan (
    plan_id text PRIMARY KEY CHECK (plan_id ~ '^[0-9a-f]{64}$'),
    scope text NOT NULL CHECK (scope ~ '^[a-zA-Z0-9_-]{1,48}$'),
    pipeline text NOT NULL CHECK (pipeline IN ('RELEASE_AUDIT')),
    business_window bigint NOT NULL CHECK (business_window > 0),
    dataset_id text NOT NULL CHECK (dataset_id ~ '^[0-9a-f]{64}$'),
    input_digest text NOT NULL CHECK (input_digest ~ '^[0-9a-f]{64}$'),
    revision integer NOT NULL CHECK (revision > 0),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (scope,pipeline,business_window,input_digest,revision)
);
COMMENT ON TABLE jobs_v1.plan IS '受控目录预登记的不可变计划。仅执行器可以登记';
COMMENT ON COLUMN jobs_v1.plan.plan_id IS '规范化之前的计划文件 SHA256';
COMMENT ON COLUMN jobs_v1.plan.scope IS '授权范围';
COMMENT ON COLUMN jobs_v1.plan.pipeline IS '已实现且可重放的白名单管线';
COMMENT ON COLUMN jobs_v1.plan.business_window IS '业务窗口截止秒';
COMMENT ON COLUMN jobs_v1.plan.dataset_id IS '冻结训练集编号';
COMMENT ON COLUMN jobs_v1.plan.input_digest IS '规范输入摘要，不含窗口和重算号';
COMMENT ON COLUMN jobs_v1.plan.revision IS '显式重算号';
COMMENT ON COLUMN jobs_v1.plan.created_at IS '受控计划登记时间';

CREATE TABLE jobs_v1.job_run (
    run_id uuid PRIMARY KEY,
    plan_id text NOT NULL UNIQUE REFERENCES jobs_v1.plan,
    state text NOT NULL CHECK (state IN ('PENDING','RUNNING','SUCCEEDED','FAILED','CANCELLED')),
    version bigint NOT NULL DEFAULT 0,
    fence bigint NOT NULL DEFAULT 0,
    owner_id uuid,
    lease_until timestamptz,
    failure_code text,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    finished_at timestamptz,
    CHECK ((state='RUNNING')=(lease_until IS NOT NULL AND owner_id IS NOT NULL))
);
COMMENT ON TABLE jobs_v1.job_run IS '一份不可变计划只对应一个逻辑运行';
COMMENT ON COLUMN jobs_v1.job_run.run_id IS '运行编号';
COMMENT ON COLUMN jobs_v1.job_run.plan_id IS '不可变计划，关联范围与输入';
COMMENT ON COLUMN jobs_v1.job_run.state IS '执行状态，质量结论独立存储';
COMMENT ON COLUMN jobs_v1.job_run.version IS '受理命令的乐观版本';
COMMENT ON COLUMN jobs_v1.job_run.fence IS '每次合法领取递增的写入令牌';
COMMENT ON COLUMN jobs_v1.job_run.owner_id IS '本次执行实例的随机编号';
COMMENT ON COLUMN jobs_v1.job_run.lease_until IS '数据库时钟定义的写入权限截止';
COMMENT ON COLUMN jobs_v1.job_run.failure_code IS '目录中的失败码';
COMMENT ON COLUMN jobs_v1.job_run.created_at IS '首次提交时间';
COMMENT ON COLUMN jobs_v1.job_run.finished_at IS '最近的终态时间';

CREATE TABLE jobs_v1.job_attempt (
    run_id uuid NOT NULL REFERENCES jobs_v1.job_run,
    fence bigint NOT NULL,
    owner_id uuid NOT NULL,
    trigger_ref text NOT NULL,
    trace_id text NOT NULL,
    state text NOT NULL CHECK (state IN ('RUNNING','SUCCEEDED','FAILED','EXPIRED','CANCELLED')),
    failure_code text,
    started_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    finished_at timestamptz,
    PRIMARY KEY (run_id,fence)
);
COMMENT ON TABLE jobs_v1.job_attempt IS '领取尝试记录，丢租只结束该次尝试';
COMMENT ON COLUMN jobs_v1.job_attempt.run_id IS '逻辑运行';
COMMENT ON COLUMN jobs_v1.job_attempt.fence IS '写令牌即尝试序号';
COMMENT ON COLUMN jobs_v1.job_attempt.owner_id IS '执行实例';
COMMENT ON COLUMN jobs_v1.job_attempt.trigger_ref IS 'CLI、调度日志或受理命令关联号';
COMMENT ON COLUMN jobs_v1.job_attempt.trace_id IS '本次执行跟踪编号';
COMMENT ON COLUMN jobs_v1.job_attempt.state IS '单次结果';
COMMENT ON COLUMN jobs_v1.job_attempt.failure_code IS '失败码';
COMMENT ON COLUMN jobs_v1.job_attempt.started_at IS '开始时间';
COMMENT ON COLUMN jobs_v1.job_attempt.finished_at IS '结束时间';

CREATE TABLE jobs_v1.job_step (
    run_id uuid NOT NULL REFERENCES jobs_v1.job_run,
    step text NOT NULL,
    ordinal integer NOT NULL,
    parts integer NOT NULL CHECK (parts>0),
    committed integer NOT NULL DEFAULT 0 CHECK (committed BETWEEN 0 AND parts),
    state text NOT NULL DEFAULT 'PENDING' CHECK (state IN ('PENDING','RUNNING','SUCCEEDED','FAILED','SKIPPED','CANCELLED')),
    updated_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (run_id,step),
    UNIQUE (run_id,ordinal)
);
COMMENT ON TABLE jobs_v1.job_step IS '管线的有序分区步骤，依赖顺序由执行器展开';
COMMENT ON COLUMN jobs_v1.job_step.run_id IS '逻辑运行';
COMMENT ON COLUMN jobs_v1.job_step.step IS '白名单步骤编码';
COMMENT ON COLUMN jobs_v1.job_step.ordinal IS '依赖顺序';
COMMENT ON COLUMN jobs_v1.job_step.parts IS '冻结分区数';
COMMENT ON COLUMN jobs_v1.job_step.committed IS '已提交分区数';
COMMENT ON COLUMN jobs_v1.job_step.state IS '步骤状态';
COMMENT ON COLUMN jobs_v1.job_step.updated_at IS '最近变更时间';

CREATE TABLE jobs_v1.job_checkpoint (
    run_id uuid NOT NULL,
    step text NOT NULL,
    part integer NOT NULL CHECK (part>=0),
    fence bigint NOT NULL,
    payload text NOT NULL CHECK (octet_length(payload) BETWEEN 1 AND 65536),
    digest text NOT NULL CHECK (digest ~ '^[0-9a-f]{64}$'),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (run_id,step,part),
    FOREIGN KEY (run_id,step) REFERENCES jobs_v1.job_step,
    FOREIGN KEY (run_id,fence) REFERENCES jobs_v1.job_attempt
);
COMMENT ON TABLE jobs_v1.job_checkpoint IS '成功分区的不可变聚合结果，不含用户样本';
COMMENT ON COLUMN jobs_v1.job_checkpoint.run_id IS '运行编号';
COMMENT ON COLUMN jobs_v1.job_checkpoint.step IS '步骤编码';
COMMENT ON COLUMN jobs_v1.job_checkpoint.part IS '分区号，从零开始';
COMMENT ON COLUMN jobs_v1.job_checkpoint.fence IS '原提交尝试';
COMMENT ON COLUMN jobs_v1.job_checkpoint.payload IS '可复用的分区结果';
COMMENT ON COLUMN jobs_v1.job_checkpoint.digest IS '输入、步骤、分区和结果摘要';
COMMENT ON COLUMN jobs_v1.job_checkpoint.created_at IS '分区提交时间';

CREATE INDEX run_order ON jobs_v1.job_run (created_at DESC,run_id DESC);
CREATE INDEX plan_lookup ON jobs_v1.plan (scope,created_at DESC,plan_id);
