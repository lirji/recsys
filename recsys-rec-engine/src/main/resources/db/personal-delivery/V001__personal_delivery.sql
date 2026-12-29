CREATE SCHEMA personal_delivery_v1;
COMMENT ON SCHEMA personal_delivery_v1 IS '受权自然推荐的独立来源、交付与资格';
CREATE TABLE personal_delivery_v1.policy (
    scope text NOT NULL,
    source text NOT NULL CHECK (source ~ '^[a-f0-9]{64}$'),
    version text NOT NULL CHECK (version ~ '^[A-Za-z0-9_.-]{1,64}$'),
    traffic text NOT NULL CHECK (traffic IN ('ISOLATED','VERIFIED_VISIBLE')),
    approval text NOT NULL CHECK (length(approval) BETWEEN 1 AND 120),
    ratio int NOT NULL CHECK (ratio BETWEEN 1 AND 10000),
    duration_ms int NOT NULL CHECK (duration_ms BETWEEN 1 AND 300000),
    ttl_ms bigint NOT NULL CHECK (ttl_ms BETWEEN duration_ms AND 86400000),
    active boolean NOT NULL DEFAULT false,
    revoked boolean NOT NULL DEFAULT false,
    allow_search boolean NOT NULL DEFAULT false,
    PRIMARY KEY(scope,source,version),
    CHECK (NOT (active AND revoked))
);
COMMENT ON TABLE personal_delivery_v1.policy IS '按客户端登记的测量政策，历史版本原样保留';
COMMENT ON COLUMN personal_delivery_v1.policy.scope IS '部署范围';
COMMENT ON COLUMN personal_delivery_v1.policy.source IS '试点客户端引用';
COMMENT ON COLUMN personal_delivery_v1.policy.version IS '同来源唯一政策版本';
COMMENT ON COLUMN personal_delivery_v1.policy.traffic IS '试点与已批准正式来源分开';
COMMENT ON COLUMN personal_delivery_v1.policy.approval IS '政策授权引用';
COMMENT ON COLUMN personal_delivery_v1.policy.ratio IS '最低可见比例万分数';
COMMENT ON COLUMN personal_delivery_v1.policy.duration_ms IS '连续可见下限毫秒';
COMMENT ON COLUMN personal_delivery_v1.policy.ttl_ms IS '资格有效毫秒';
COMMENT ON COLUMN personal_delivery_v1.policy.active IS '当前签发版本';
COMMENT ON COLUMN personal_delivery_v1.policy.revoked IS '紧急禁用历史核验';
COMMENT ON COLUMN personal_delivery_v1.policy.allow_search IS '是否允许查询文本';

CREATE TABLE personal_delivery_v1.content_grant (
    scope text NOT NULL,
    source text NOT NULL CHECK (source ~ '^[a-f0-9]{64}$'),
    item_id bigint NOT NULL CHECK(item_id>0),
    approval text NOT NULL CHECK (length(approval) BETWEEN 1 AND 120),
    valid_until timestamptz NOT NULL,
    enabled boolean NOT NULL DEFAULT false,
    PRIMARY KEY(scope,source,item_id)
);
COMMENT ON TABLE personal_delivery_v1.content_grant IS '来源可用的物品清单，范围缺失时不得展示';
COMMENT ON COLUMN personal_delivery_v1.content_grant.scope IS '部署范围';
COMMENT ON COLUMN personal_delivery_v1.content_grant.source IS '受权的客户端';
COMMENT ON COLUMN personal_delivery_v1.content_grant.item_id IS '允许展示的物品';
COMMENT ON COLUMN personal_delivery_v1.content_grant.approval IS '授权引用';
COMMENT ON COLUMN personal_delivery_v1.content_grant.valid_until IS '最晚许可时刻';
COMMENT ON COLUMN personal_delivery_v1.content_grant.enabled IS '下架或撤权立即失效';

CREATE TABLE personal_delivery_v1.delivery (
    scope text NOT NULL,
    subject text NOT NULL CHECK(subject ~ '^[a-f0-9]{64}$'),
    source text NOT NULL,
    user_id bigint NOT NULL CHECK(user_id>0),
    operation_id uuid NOT NULL,
    delivery_id uuid PRIMARY KEY,
    intent text NOT NULL CHECK(intent ~ '^[a-f0-9]{64}$'),
    scene text NOT NULL CHECK(scene IN ('FEED','SEARCH','RELATED')),
    size int NOT NULL CHECK(size BETWEEN 1 AND 50),
    session_ref uuid,
    device text NOT NULL,
    policy_version text NOT NULL,
    experiment_version text NOT NULL,
    state text NOT NULL CHECK(state IN ('READY','RUNNING','COMPLETE')),
    fence bigint NOT NULL DEFAULT 0,
    lease_until timestamptz,
    bucket text,
    requested text,
    served text,
    reason text,
    artifact text,
    preference_version bigint,
    issued_ms bigint,
    expires_ms bigint,
    slots int,
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE(scope,subject,operation_id),
    UNIQUE(scope,delivery_id),
    FOREIGN KEY(scope,source,policy_version) REFERENCES personal_delivery_v1.policy(scope,source,version),
    CHECK ((state='RUNNING')=(lease_until IS NOT NULL)),
    CHECK (state!='COMPLETE' OR issued_ms IS NOT NULL AND expires_ms IS NOT NULL AND expires_ms>issued_ms AND slots IS NOT NULL AND slots BETWEEN 0 AND size AND preference_version IS NOT NULL AND requested IS NOT NULL AND served IS NOT NULL AND reason IS NOT NULL AND bucket IS NOT NULL)
);
COMMENT ON TABLE personal_delivery_v1.delivery IS '交付意图与租约，冻结实验和测量政策，不留查询明文';
COMMENT ON COLUMN personal_delivery_v1.delivery.scope IS '部署范围';
COMMENT ON COLUMN personal_delivery_v1.delivery.subject IS '授权主体';
COMMENT ON COLUMN personal_delivery_v1.delivery.source IS '客户端引用';
COMMENT ON COLUMN personal_delivery_v1.delivery.user_id IS '冻结绑定，重绑后不能重放';
COMMENT ON COLUMN personal_delivery_v1.delivery.operation_id IS '登录主体下的原始命令号';
COMMENT ON COLUMN personal_delivery_v1.delivery.delivery_id IS '服务端交付号';
COMMENT ON COLUMN personal_delivery_v1.delivery.intent IS '规范化输入摘要';
COMMENT ON COLUMN personal_delivery_v1.delivery.scene IS '受权场景';
COMMENT ON COLUMN personal_delivery_v1.delivery.size IS '请求上限';
COMMENT ON COLUMN personal_delivery_v1.delivery.session_ref IS '可选的服务端会话';
COMMENT ON COLUMN personal_delivery_v1.delivery.device IS '会话签发时的终端引用或无会话标记';
COMMENT ON COLUMN personal_delivery_v1.delivery.policy_version IS '已登记测量政策';
COMMENT ON COLUMN personal_delivery_v1.delivery.experiment_version IS '计算开始时冻结的实验版本';
COMMENT ON COLUMN personal_delivery_v1.delivery.state IS '有限状态';
COMMENT ON COLUMN personal_delivery_v1.delivery.fence IS '执行代次';
COMMENT ON COLUMN personal_delivery_v1.delivery.lease_until IS '运行租约';
COMMENT ON COLUMN personal_delivery_v1.delivery.bucket IS '实际实验臂';
COMMENT ON COLUMN personal_delivery_v1.delivery.requested IS '请求策略';
COMMENT ON COLUMN personal_delivery_v1.delivery.served IS '实际策略';
COMMENT ON COLUMN personal_delivery_v1.delivery.reason IS '回退原因码';
COMMENT ON COLUMN personal_delivery_v1.delivery.artifact IS '实际制品引用';
COMMENT ON COLUMN personal_delivery_v1.delivery.preference_version IS '入选前规则版本';
COMMENT ON COLUMN personal_delivery_v1.delivery.issued_ms IS '权威签发时间';
COMMENT ON COLUMN personal_delivery_v1.delivery.expires_ms IS '资格截止时间';
COMMENT ON COLUMN personal_delivery_v1.delivery.slots IS '最终入选数量';
COMMENT ON COLUMN personal_delivery_v1.delivery.created_at IS '首次登记时间';

CREATE TABLE personal_delivery_v1.delivery_snapshot (
    scope text NOT NULL,
    delivery_id uuid NOT NULL,
    item_id bigint NOT NULL CHECK(item_id>0),
    position int NOT NULL CHECK(position BETWEEN 1 AND 50),
    exposure_id uuid NOT NULL,
    receipt_ref uuid NOT NULL,
    category text,
    content_sha text NOT NULL CHECK(content_sha ~ '^[a-f0-9]{64}$'),
    reason_ref uuid,
    reason_code text,
    template text NOT NULL,
    PRIMARY KEY(scope,exposure_id),
    UNIQUE(scope,receipt_ref),
    UNIQUE(scope,reason_ref),
    UNIQUE(scope,delivery_id,position),
    UNIQUE(scope,delivery_id,item_id),
    FOREIGN KEY(scope,delivery_id) REFERENCES personal_delivery_v1.delivery(scope,delivery_id),
    CHECK ((reason_ref IS NULL)=(reason_code IS NULL))
);
COMMENT ON TABLE personal_delivery_v1.delivery_snapshot IS '最终入选的不可变物品、位置与回执资格，内容变化后不再重给旧资格';
COMMENT ON COLUMN personal_delivery_v1.delivery_snapshot.scope IS '部署范围';
COMMENT ON COLUMN personal_delivery_v1.delivery_snapshot.delivery_id IS '关联一份冻结来源和政策的交付';
COMMENT ON COLUMN personal_delivery_v1.delivery_snapshot.item_id IS '冻结物品';
COMMENT ON COLUMN personal_delivery_v1.delivery_snapshot.position IS '原位次';
COMMENT ON COLUMN personal_delivery_v1.delivery_snapshot.exposure_id IS '唯一曝光标识';
COMMENT ON COLUMN personal_delivery_v1.delivery_snapshot.receipt_ref IS '只可由同一主体使用的资格引用';
COMMENT ON COLUMN personal_delivery_v1.delivery_snapshot.category IS '交付时的可披露类目';
COMMENT ON COLUMN personal_delivery_v1.delivery_snapshot.content_sha IS '交付内容摘要';
COMMENT ON COLUMN personal_delivery_v1.delivery_snapshot.reason_ref IS '公开理由引用';
COMMENT ON COLUMN personal_delivery_v1.delivery_snapshot.reason_code IS '可披露的来源模板码';
COMMENT ON COLUMN personal_delivery_v1.delivery_snapshot.template IS '冻结模板版本';

CREATE TABLE personal_delivery_v1.access_log (
    audit_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    scope text NOT NULL,
    source text NOT NULL,
    subject text NOT NULL,
    operation text NOT NULL,
    ref uuid NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT now()
);
COMMENT ON TABLE personal_delivery_v1.access_log IS '受权交付和回执资格回查审计';
COMMENT ON COLUMN personal_delivery_v1.access_log.audit_id IS '审计号';
COMMENT ON COLUMN personal_delivery_v1.access_log.scope IS '部署范围';
COMMENT ON COLUMN personal_delivery_v1.access_log.source IS '客户端来源';
COMMENT ON COLUMN personal_delivery_v1.access_log.subject IS '本人引用';
COMMENT ON COLUMN personal_delivery_v1.access_log.operation IS '服务动作';
COMMENT ON COLUMN personal_delivery_v1.access_log.ref IS '命令、交付或资格引用';
COMMENT ON COLUMN personal_delivery_v1.access_log.recorded_at IS '服务端时间';

CREATE UNIQUE INDEX issuing_policy ON personal_delivery_v1.policy(scope,source) WHERE active;
CREATE INDEX personal_recent ON personal_delivery_v1.delivery(scope,subject,created_at DESC);

-- 允许切换签发状态、紧急撤销和停写，不能原位修改已经签发的测量规则。
CREATE FUNCTION personal_delivery_v1.guard() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF TG_OP='UPDATE' AND TG_TABLE_NAME='policy' THEN
    IF (to_jsonb(NEW)-'active'-'revoked')=(to_jsonb(OLD)-'active'-'revoked') AND NOT OLD.revoked THEN
      RETURN NEW;
    END IF;
  ELSIF TG_OP='UPDATE' AND TG_TABLE_NAME='delivery' THEN
    IF OLD.state!='COMPLETE' AND
       (NEW.scope,NEW.subject,NEW.source,NEW.user_id,NEW.operation_id,NEW.delivery_id,NEW.intent,NEW.scene,
        NEW.size,NEW.session_ref,NEW.device,NEW.policy_version,NEW.experiment_version,NEW.created_at)
       IS NOT DISTINCT FROM
       (OLD.scope,OLD.subject,OLD.source,OLD.user_id,OLD.operation_id,OLD.delivery_id,OLD.intent,OLD.scene,
        OLD.size,OLD.session_ref,OLD.device,OLD.policy_version,OLD.experiment_version,OLD.created_at) THEN RETURN NEW;
    END IF;
  END IF;
  RAISE EXCEPTION 'immutable delivery evidence';
END $$;
CREATE TRIGGER immutable_policy BEFORE UPDATE OR DELETE ON personal_delivery_v1.policy FOR EACH ROW EXECUTE FUNCTION personal_delivery_v1.guard();
CREATE TRIGGER immutable_delivery BEFORE UPDATE OR DELETE ON personal_delivery_v1.delivery FOR EACH ROW EXECUTE FUNCTION personal_delivery_v1.guard();
CREATE TRIGGER immutable_item BEFORE UPDATE OR DELETE ON personal_delivery_v1.delivery_snapshot FOR EACH ROW EXECUTE FUNCTION personal_delivery_v1.guard();
