-- 仅在独立模拟库执行，所有权归安装角色。审批主体与三个运行角色在库外分配。
CREATE SCHEMA simulation_v1;
COMMENT ON SCHEMA simulation_v1 IS '已获准轨迹和隔离的非资金模拟运行记录';
CREATE TABLE simulation_v1.access_policy (
    scope text PRIMARY KEY CHECK(scope ~ '^[A-Za-z0-9_-]{1,48}$'),
    approval text NOT NULL CHECK(length(approval) BETWEEN 1 AND 128),
    controller name NOT NULL UNIQUE,
    runner name NOT NULL UNIQUE,
    publisher name NOT NULL UNIQUE,
    accepting boolean NOT NULL DEFAULT false,
    running boolean NOT NULL DEFAULT false,
    reading boolean NOT NULL DEFAULT false,
    CHECK(controller<>runner AND runner<>publisher AND publisher<>controller)
);
COMMENT ON TABLE simulation_v1.access_policy IS '模拟独立数据库和角色核准清单';
COMMENT ON COLUMN simulation_v1.access_policy.scope IS '部署范围';
COMMENT ON COLUMN simulation_v1.access_policy.approval IS '隔离演练批准引用';
COMMENT ON COLUMN simulation_v1.access_policy.controller IS '只读摘要与提交场景的管理角色';
COMMENT ON COLUMN simulation_v1.access_policy.runner IS '只读原文及提交聚合结果的离线角色';
COMMENT ON COLUMN simulation_v1.access_policy.publisher IS '只可追加候选快照的导入角色';
COMMENT ON COLUMN simulation_v1.access_policy.accepting IS '新模拟准入开关，关闭不终止在途';
COMMENT ON COLUMN simulation_v1.access_policy.running IS '允许离线领取及续办';
COMMENT ON COLUMN simulation_v1.access_policy.reading IS '允许管理端读取';

CREATE TABLE simulation_v1.source (
    seq bigint GENERATED ALWAYS AS IDENTITY UNIQUE,
    scope text NOT NULL REFERENCES simulation_v1.access_policy(scope),
    snapshot_id text NOT NULL,
    advertiser_id bigint NOT NULL CHECK(advertiser_id>0),
    manifest bytea NOT NULL CHECK(octet_length(manifest) BETWEEN 1 AND 8192),
    manifest_sha text NOT NULL CHECK(manifest_sha=encode(sha256(manifest),'hex')),
    payload_sha text NOT NULL CHECK(payload_sha ~ '^[a-f0-9]{64}$'),
    expires_ms bigint NOT NULL CHECK(expires_ms>0),
    approval text,
    accepting boolean NOT NULL DEFAULT false,
    readable boolean NOT NULL DEFAULT false,
    created_ms bigint NOT NULL DEFAULT (extract(epoch FROM clock_timestamp())*1000)::bigint,
    PRIMARY KEY(scope,snapshot_id),
    UNIQUE(scope,snapshot_id,advertiser_id,payload_sha),
    CHECK(NOT (accepting OR readable) OR (approval IS NOT NULL AND length(approval) BETWEEN 1 AND 128))
);
COMMENT ON TABLE simulation_v1.source IS '不可替换的模拟候选快照元数据，单独授权可用性';
COMMENT ON COLUMN simulation_v1.source.seq IS '单调列表游标';
COMMENT ON COLUMN simulation_v1.source.scope IS '批准范围';
COMMENT ON COLUMN simulation_v1.source.snapshot_id IS '快照编号';
COMMENT ON COLUMN simulation_v1.source.advertiser_id IS '唯一广告主';
COMMENT ON COLUMN simulation_v1.source.manifest IS '冻结版本与历史留出期汇总';
COMMENT ON COLUMN simulation_v1.source.manifest_sha IS '元数据内容摘要';
COMMENT ON COLUMN simulation_v1.source.payload_sha IS '轨迹文件原文摘要';
COMMENT ON COLUMN simulation_v1.source.expires_ms IS '场景准入和估计有效截止';
COMMENT ON COLUMN simulation_v1.source.approval IS '快照引用批准凭据';
COMMENT ON COLUMN simulation_v1.source.accepting IS '是否允许建立新运行';
COMMENT ON COLUMN simulation_v1.source.readable IS '是否仍允许读取与处理';
COMMENT ON COLUMN simulation_v1.source.created_ms IS '写入投影时间';

CREATE TABLE simulation_v1.trajectory (
    scope text NOT NULL,
    snapshot_id text NOT NULL,
    advertiser_id bigint NOT NULL,
    payload_sha text NOT NULL,
    payload bytea NOT NULL CHECK(octet_length(payload) BETWEEN 1 AND 8388608 AND payload_sha=encode(sha256(payload),'hex')),
    PRIMARY KEY(scope,snapshot_id),
    FOREIGN KEY(scope,snapshot_id,advertiser_id,payload_sha) REFERENCES simulation_v1.source(scope,snapshot_id,advertiser_id,payload_sha)
);
COMMENT ON TABLE simulation_v1.trajectory IS '隔离匿名机会原文，管理服务无读取权限';
COMMENT ON COLUMN simulation_v1.trajectory.scope IS '部署范围';
COMMENT ON COLUMN simulation_v1.trajectory.snapshot_id IS '快照编号';
COMMENT ON COLUMN simulation_v1.trajectory.advertiser_id IS '广告主编号';
COMMENT ON COLUMN simulation_v1.trajectory.payload_sha IS '与摘要表对应的原文哈希';
COMMENT ON COLUMN simulation_v1.trajectory.payload IS '仅执行者可读的轨迹';

CREATE TABLE simulation_v1.run (
    seq bigint GENERATED ALWAYS AS IDENTITY UNIQUE,
    scope text NOT NULL,
    advertiser_id bigint NOT NULL,
    run_id text NOT NULL,
    snapshot_id text NOT NULL,
    payload_sha text NOT NULL,
    frozen bytea NOT NULL CHECK(octet_length(frozen) BETWEEN 1 AND 4096),
    frozen_sha text NOT NULL CHECK(frozen_sha=encode(sha256(frozen),'hex')),
    state text NOT NULL DEFAULT 'QUEUED' CHECK(state IN ('QUEUED','RUNNING','SUCCEEDED','CANCELLED','EXPIRED','REVOKED','FAILED')),
    attempt int NOT NULL DEFAULT 0 CHECK(attempt BETWEEN 0 AND 3),
    fence bigint NOT NULL DEFAULT 0 CHECK(fence>=0),
    lease_until bigint,
    reason text,
    result bytea CHECK(octet_length(result) BETWEEN 1 AND 16384),
    result_sha text,
    created_ms bigint NOT NULL DEFAULT (extract(epoch FROM clock_timestamp())*1000)::bigint,
    updated_ms bigint NOT NULL DEFAULT (extract(epoch FROM clock_timestamp())*1000)::bigint,
    PRIMARY KEY(scope,advertiser_id,run_id),
    FOREIGN KEY(scope,snapshot_id,advertiser_id,payload_sha) REFERENCES simulation_v1.source(scope,snapshot_id,advertiser_id,payload_sha),
    CHECK((state='RUNNING')=(lease_until IS NOT NULL)),
    CHECK((state='SUCCEEDED')=(result IS NOT NULL) AND (result IS NULL)=(result_sha IS NULL) AND result_sha=encode(sha256(result),'hex'))
);
COMMENT ON TABLE simulation_v1.run IS '广告主模拟队列和唯一结果，取消及接管均推进栅栏';
COMMENT ON COLUMN simulation_v1.run.seq IS '列表游标';
COMMENT ON COLUMN simulation_v1.run.scope IS '部署范围';
COMMENT ON COLUMN simulation_v1.run.advertiser_id IS '广告主编号';
COMMENT ON COLUMN simulation_v1.run.run_id IS '使用首次启动命令编号';
COMMENT ON COLUMN simulation_v1.run.snapshot_id IS '输入版本引用';
COMMENT ON COLUMN simulation_v1.run.payload_sha IS '固定轨迹内容摘要';
COMMENT ON COLUMN simulation_v1.run.frozen IS '已验权的预算、时段及模拟变量';
COMMENT ON COLUMN simulation_v1.run.frozen_sha IS '提交输入摘要';
COMMENT ON COLUMN simulation_v1.run.state IS '持久执行状态';
COMMENT ON COLUMN simulation_v1.run.attempt IS '领取次数';
COMMENT ON COLUMN simulation_v1.run.fence IS '领取和撤销栅栏';
COMMENT ON COLUMN simulation_v1.run.lease_until IS '执行租约截止毫秒';
COMMENT ON COLUMN simulation_v1.run.reason IS '对外稳定失败原因';
COMMENT ON COLUMN simulation_v1.run.result IS '仅含聚合区间与可解释限制';
COMMENT ON COLUMN simulation_v1.run.result_sha IS '唯一成功结果校验值';
COMMENT ON COLUMN simulation_v1.run.created_ms IS '受理时间毫秒';
COMMENT ON COLUMN simulation_v1.run.updated_ms IS '最新状态时间毫秒';

CREATE TABLE simulation_v1.command (
    scope text NOT NULL,
    advertiser_id bigint NOT NULL,
    command_id text NOT NULL,
    actor_sha text NOT NULL CHECK(actor_sha ~ '^[a-f0-9]{64}$'),
    intent text NOT NULL CHECK(intent ~ '^[a-f0-9]{64}$'),
    action text NOT NULL CHECK(action IN ('START','CANCEL')),
    run_id text NOT NULL,
    created_ms bigint NOT NULL DEFAULT (extract(epoch FROM clock_timestamp())*1000)::bigint,
    PRIMARY KEY(scope,advertiser_id,command_id),
    FOREIGN KEY(scope,advertiser_id,run_id) REFERENCES simulation_v1.run(scope,advertiser_id,run_id)
);
COMMENT ON TABLE simulation_v1.command IS '模拟命令原号审计和成功语义去重';
COMMENT ON COLUMN simulation_v1.command.scope IS '部署范围';
COMMENT ON COLUMN simulation_v1.command.advertiser_id IS '广告主编号';
COMMENT ON COLUMN simulation_v1.command.command_id IS '原命令号';
COMMENT ON COLUMN simulation_v1.command.actor_sha IS '权威经办身份摘要';
COMMENT ON COLUMN simulation_v1.command.intent IS '规范化场景指纹';
COMMENT ON COLUMN simulation_v1.command.action IS '请求动作';
COMMENT ON COLUMN simulation_v1.command.run_id IS '引用运行';
COMMENT ON COLUMN simulation_v1.command.created_ms IS '审计时间毫秒';

-- 原始轨迹的权限隔离到数据库，每个模拟库只登记一个范围。
CREATE UNIQUE INDEX simulation_single_realm ON simulation_v1.access_policy ((true));
CREATE INDEX simulation_sources ON simulation_v1.source(scope,advertiser_id,seq DESC);
CREATE INDEX simulation_history ON simulation_v1.run(scope,advertiser_id,seq DESC);
CREATE INDEX simulation_pending ON simulation_v1.run(scope,seq) WHERE state IN ('QUEUED','RUNNING');

-- 不信任客户端写入状态。仅允许在途接管、取消和一次性终态，已提交原始输入不可更新。
CREATE FUNCTION simulation_v1.transition() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.state NOT IN ('QUEUED','RUNNING') OR NEW.fence<>OLD.fence+1
       OR NEW.state NOT IN ('RUNNING','SUCCEEDED','FAILED','EXPIRED','REVOKED','CANCELLED')
       OR NEW.attempt<>OLD.attempt+(CASE WHEN NEW.state='RUNNING' THEN 1 ELSE 0 END)
       OR (OLD.state='RUNNING' AND NEW.state='RUNNING' AND OLD.lease_until>(extract(epoch FROM clock_timestamp())*1000)::bigint)
       OR (NEW.state='SUCCEEDED' AND OLD.state<>'RUNNING')
       OR (NEW.scope,NEW.advertiser_id,NEW.run_id,NEW.seq,NEW.snapshot_id,NEW.payload_sha,NEW.frozen_sha,NEW.created_ms)
          IS DISTINCT FROM (OLD.scope,OLD.advertiser_id,OLD.run_id,OLD.seq,OLD.snapshot_id,OLD.payload_sha,OLD.frozen_sha,OLD.created_ms)
    THEN RAISE EXCEPTION 'invalid simulation transition'; END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER simulation_transition BEFORE UPDATE ON simulation_v1.run
    FOR EACH ROW EXECUTE FUNCTION simulation_v1.transition();

-- 安装者显式传入独立角色名授予最小权限。业务角色自身不能批准轨迹或调整准入策略。
REVOKE ALL ON SCHEMA simulation_v1 FROM PUBLIC;

CREATE FUNCTION simulation_v1.permitted(realm text, actor text) RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT EXISTS(
        SELECT 1 FROM simulation_v1.access_policy p JOIN pg_roles r ON r.rolname=current_user
         JOIN pg_database db ON db.datname=current_database()
         WHERE p.scope=realm AND NOT (r.rolsuper OR r.rolcreaterole OR r.rolcreatedb OR r.rolbypassrls)
           AND NOT pg_has_role(current_user,db.datdba,'MEMBER')
           AND NOT has_schema_privilege(current_user,'simulation_v1','CREATE')
           AND NOT EXISTS(SELECT 1 FROM pg_namespace WHERE nspname IN ('ad_pilot_v1','finance_v1','ad_trial_v1'))
           AND NOT EXISTS(SELECT 1 FROM pg_class WHERE relname IN ('ad_servable','ad_event','ad_budget','ad_reservation'))
           AND CASE actor
              WHEN 'CONTROLLER' THEN p.controller=current_user AND p.reading
                AND NOT has_table_privilege(current_user,'simulation_v1.trajectory','SELECT')
              WHEN 'WORKER' THEN p.runner=current_user AND p.running
                AND NOT has_table_privilege(current_user,'simulation_v1.command','INSERT')
              WHEN 'PUBLISHER' THEN p.publisher=current_user
                AND NOT has_any_column_privilege(current_user,'simulation_v1.run','UPDATE')
              ELSE false END
    )
$$;
COMMENT ON FUNCTION simulation_v1.permitted(text,text) IS '按部署、职责、独立数据库和执行角色核实最小权限';
