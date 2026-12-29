CREATE SCHEMA personal_receipt_v1;
COMMENT ON SCHEMA personal_receipt_v1 IS '按受权交付资格验收自然可见与点击的行为主库';
CREATE TABLE personal_receipt_v1.exposure (
    scope text NOT NULL,
    subject text NOT NULL,
    source text NOT NULL,
    user_id bigint NOT NULL CHECK(user_id>0),
    operation_id uuid NOT NULL,
    delivery_id uuid NOT NULL,
    exposure_id uuid NOT NULL,
    receipt_ref uuid NOT NULL,
    item_id bigint NOT NULL CHECK(item_id>0),
    position int NOT NULL CHECK(position BETWEEN 1 AND 50),
    scene text NOT NULL,
    traffic text NOT NULL CHECK(traffic IN ('VERIFIED_VISIBLE','ISOLATED')),
    policy_version text NOT NULL,
    ratio int NOT NULL,
    duration_ms int NOT NULL,
    issued_ms bigint NOT NULL,
    expires_ms bigint NOT NULL CHECK(expires_ms>issued_ms),
    bucket text NOT NULL,
    experiment_version text NOT NULL,
    requested text NOT NULL,
    served text NOT NULL,
    reason text NOT NULL,
    artifact text,
    digest text NOT NULL CHECK(digest ~ '^[a-f0-9]{64}$'),
    PRIMARY KEY(scope,exposure_id),
    UNIQUE(scope,receipt_ref),
    UNIQUE(scope,delivery_id,position),
    UNIQUE(scope,subject,source,exposure_id)
);
COMMENT ON TABLE personal_receipt_v1.exposure IS '同一资格的锁与不可变归因依据';
COMMENT ON COLUMN personal_receipt_v1.exposure.scope IS '部署范围';
COMMENT ON COLUMN personal_receipt_v1.exposure.subject IS '受权主体';
COMMENT ON COLUMN personal_receipt_v1.exposure.source IS '受权来源';
COMMENT ON COLUMN personal_receipt_v1.exposure.user_id IS '用户权威绑定';
COMMENT ON COLUMN personal_receipt_v1.exposure.operation_id IS '原交付操作';
COMMENT ON COLUMN personal_receipt_v1.exposure.delivery_id IS '原批次';
COMMENT ON COLUMN personal_receipt_v1.exposure.exposure_id IS '物品曝光号';
COMMENT ON COLUMN personal_receipt_v1.exposure.receipt_ref IS '一对一资格引用';
COMMENT ON COLUMN personal_receipt_v1.exposure.item_id IS '原交付物品';
COMMENT ON COLUMN personal_receipt_v1.exposure.position IS '原位次';
COMMENT ON COLUMN personal_receipt_v1.exposure.scene IS '场景';
COMMENT ON COLUMN personal_receipt_v1.exposure.traffic IS '测量来源等级';
COMMENT ON COLUMN personal_receipt_v1.exposure.policy_version IS '原政策版本';
COMMENT ON COLUMN personal_receipt_v1.exposure.ratio IS '可见比例门槛万分数';
COMMENT ON COLUMN personal_receipt_v1.exposure.duration_ms IS '连续可见毫秒下限';
COMMENT ON COLUMN personal_receipt_v1.exposure.issued_ms IS '签发时刻毫秒';
COMMENT ON COLUMN personal_receipt_v1.exposure.expires_ms IS '资格截止毫秒';
COMMENT ON COLUMN personal_receipt_v1.exposure.bucket IS '冻结分桶';
COMMENT ON COLUMN personal_receipt_v1.exposure.experiment_version IS '冻结实验版本';
COMMENT ON COLUMN personal_receipt_v1.exposure.requested IS '请求模型';
COMMENT ON COLUMN personal_receipt_v1.exposure.served IS '实际采用策略';
COMMENT ON COLUMN personal_receipt_v1.exposure.reason IS '回退原因';
COMMENT ON COLUMN personal_receipt_v1.exposure.artifact IS '模型引用';
COMMENT ON COLUMN personal_receipt_v1.exposure.digest IS '可信资格的固定字段摘要';

CREATE TABLE personal_receipt_v1.command (
    scope text NOT NULL,
    subject text NOT NULL,
    source text NOT NULL,
    command_id uuid NOT NULL,
    receipt_id uuid NOT NULL UNIQUE,
    exposure_id uuid NOT NULL,
    kind text NOT NULL CHECK(kind IN ('VISIBLE','CLICK')),
    intent text NOT NULL CHECK(intent ~ '^[a-f0-9]{64}$'),
    ratio int,
    duration_ms int,
    focused boolean,
    visible boolean,
    received_ms bigint NOT NULL,
    rejection text,
    PRIMARY KEY(scope,subject,command_id),
    FOREIGN KEY(scope,subject,source,exposure_id) REFERENCES personal_receipt_v1.exposure(scope,subject,source,exposure_id),
    CHECK ((kind='VISIBLE' AND ratio BETWEEN 0 AND 10000 AND duration_ms>=0 AND focused IS NOT NULL AND visible IS NOT NULL) OR (kind='CLICK' AND ratio IS NULL AND duration_ms IS NULL AND focused IS NULL AND visible IS NULL))
);
COMMENT ON TABLE personal_receipt_v1.command IS '按主体、来源和命令号隔离的原始回执记录';
COMMENT ON COLUMN personal_receipt_v1.command.scope IS '部署范围';
COMMENT ON COLUMN personal_receipt_v1.command.subject IS '本人主体';
COMMENT ON COLUMN personal_receipt_v1.command.source IS '客户端来源';
COMMENT ON COLUMN personal_receipt_v1.command.command_id IS '客户端原命令号';
COMMENT ON COLUMN personal_receipt_v1.command.receipt_id IS '本次服务端回执号';
COMMENT ON COLUMN personal_receipt_v1.command.exposure_id IS '绑定曝光号';
COMMENT ON COLUMN personal_receipt_v1.command.kind IS '测量动作';
COMMENT ON COLUMN personal_receipt_v1.command.intent IS '规范化证据摘要';
COMMENT ON COLUMN personal_receipt_v1.command.ratio IS '本次最小可见比例';
COMMENT ON COLUMN personal_receipt_v1.command.duration_ms IS '本次连续可见毫秒';
COMMENT ON COLUMN personal_receipt_v1.command.focused IS '页面是否保持焦点';
COMMENT ON COLUMN personal_receipt_v1.command.visible IS '标签页是否保持可见';
COMMENT ON COLUMN personal_receipt_v1.command.received_ms IS '服务端受理毫秒';
COMMENT ON COLUMN personal_receipt_v1.command.rejection IS '首次拒绝原因，空表示关联该曝光的唯一事实';

CREATE TABLE personal_receipt_v1.fact (
    scope text NOT NULL,
    exposure_id uuid NOT NULL,
    kind text NOT NULL CHECK(kind IN ('VISIBLE','CLICK')),
    receipt_id uuid NOT NULL UNIQUE REFERENCES personal_receipt_v1.command(receipt_id),
    observed_ms bigint NOT NULL,
    accepted_ms bigint,
    behavior_id bigint UNIQUE REFERENCES user_behavior(id),
    event_id text UNIQUE,
    PRIMARY KEY(scope,exposure_id,kind),
    FOREIGN KEY(scope,exposure_id) REFERENCES personal_receipt_v1.exposure(scope,exposure_id),
    CHECK ((accepted_ms IS NULL)=(event_id IS NULL)),
    CHECK ((kind='VISIBLE' AND accepted_ms IS NOT NULL AND behavior_id IS NULL) OR (kind='CLICK' AND ((accepted_ms IS NULL)=(behavior_id IS NULL))))
);
COMMENT ON TABLE personal_receipt_v1.fact IS '同一曝光的可见、点击各至多一份事实，早到点击暂存';
COMMENT ON COLUMN personal_receipt_v1.fact.scope IS '部署范围';
COMMENT ON COLUMN personal_receipt_v1.fact.exposure_id IS '原曝光';
COMMENT ON COLUMN personal_receipt_v1.fact.kind IS '接受的测量动作';
COMMENT ON COLUMN personal_receipt_v1.fact.receipt_id IS '第一笔有效命令的回执';
COMMENT ON COLUMN personal_receipt_v1.fact.observed_ms IS '首次事件受理时间';
COMMENT ON COLUMN personal_receipt_v1.fact.accepted_ms IS '成功核验时间，空表示待可见';
COMMENT ON COLUMN personal_receipt_v1.fact.behavior_id IS '点击事实标识';
COMMENT ON COLUMN personal_receipt_v1.fact.event_id IS '可见或既有可靠点击事件身份';

CREATE TABLE personal_receipt_v1.outbox (
    event_id uuid PRIMARY KEY,
    scope text NOT NULL,
    traffic text NOT NULL CHECK(traffic IN ('VERIFIED_VISIBLE','ISOLATED')),
    aggregate_id uuid NOT NULL,
    kind text NOT NULL CHECK(kind IN ('VISIBLE','SESSION')),
    payload text NOT NULL CHECK(length(payload) BETWEEN 1 AND 32768),
    digest text NOT NULL CHECK(digest ~ '^[a-f0-9]{64}$'),
    state text NOT NULL DEFAULT 'READY' CHECK(state IN ('READY','SENDING','PUBLISHED','PAUSED')),
    fence bigint NOT NULL DEFAULT 0,
    attempts int NOT NULL DEFAULT 0,
    due_at timestamptz NOT NULL DEFAULT now(),
    created_at timestamptz NOT NULL DEFAULT now(),
    published_at timestamptz,
    CHECK ((state='PUBLISHED')=(published_at IS NOT NULL))
);
COMMENT ON TABLE personal_receipt_v1.outbox IS '受权自然事件的同事务可靠发送义务，独立于旧测试来源';
COMMENT ON COLUMN personal_receipt_v1.outbox.event_id IS '逻辑事件号';
COMMENT ON COLUMN personal_receipt_v1.outbox.scope IS '部署范围';
COMMENT ON COLUMN personal_receipt_v1.outbox.traffic IS '实际流量类别';
COMMENT ON COLUMN personal_receipt_v1.outbox.aggregate_id IS '曝光号或会话号';
COMMENT ON COLUMN personal_receipt_v1.outbox.kind IS '独立事件类型';
COMMENT ON COLUMN personal_receipt_v1.outbox.payload IS '不可变事件原文';
COMMENT ON COLUMN personal_receipt_v1.outbox.digest IS '发送前核对摘要';
COMMENT ON COLUMN personal_receipt_v1.outbox.state IS '发送状态';
COMMENT ON COLUMN personal_receipt_v1.outbox.fence IS '每次领取的新代次';
COMMENT ON COLUMN personal_receipt_v1.outbox.attempts IS '持久尝试预算';
COMMENT ON COLUMN personal_receipt_v1.outbox.due_at IS '下次可发送或可接管时间';
COMMENT ON COLUMN personal_receipt_v1.outbox.created_at IS '创建时间';
COMMENT ON COLUMN personal_receipt_v1.outbox.published_at IS '收到代理确认的时间';

CREATE TABLE personal_receipt_v1.access_log (
    audit_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    scope text NOT NULL,
    subject text NOT NULL,
    source text NOT NULL,
    command_id uuid NOT NULL,
    operation text NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT now()
);
COMMENT ON TABLE personal_receipt_v1.access_log IS '受权回执审计，不包含原始浏览器证据';
COMMENT ON COLUMN personal_receipt_v1.access_log.audit_id IS '审计序号';
COMMENT ON COLUMN personal_receipt_v1.access_log.scope IS '部署范围';
COMMENT ON COLUMN personal_receipt_v1.access_log.subject IS '当前主体';
COMMENT ON COLUMN personal_receipt_v1.access_log.source IS '客户端来源';
COMMENT ON COLUMN personal_receipt_v1.access_log.command_id IS '命令号';
COMMENT ON COLUMN personal_receipt_v1.access_log.operation IS '核对或上报';
COMMENT ON COLUMN personal_receipt_v1.access_log.recorded_at IS '服务端时刻';

CREATE INDEX receipt_exposure ON personal_receipt_v1.command(scope,exposure_id,kind);
CREATE INDEX receipt_pending ON personal_receipt_v1.outbox(scope,due_at,event_id) WHERE state IN ('READY','SENDING');
CREATE INDEX waiting_click ON personal_receipt_v1.fact(scope,observed_ms) WHERE accepted_ms IS NULL;

-- 归因和原始证据一经写入即冻结，事实只允许待关联点击的一次确认。
CREATE FUNCTION personal_receipt_v1.guard_evidence() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_TABLE_NAME='fact' THEN
        IF OLD.kind='CLICK' AND OLD.accepted_ms IS NULL AND NEW.accepted_ms>=OLD.observed_ms AND
          (OLD.scope,OLD.exposure_id,OLD.kind,OLD.receipt_id,OLD.observed_ms)
          IS NOT DISTINCT FROM (NEW.scope,NEW.exposure_id,NEW.kind,NEW.receipt_id,NEW.observed_ms) THEN
            RETURN NEW;
        END IF;
    ELSIF TG_TABLE_NAME='outbox' THEN
        IF (OLD.event_id,OLD.scope,OLD.traffic,OLD.aggregate_id,OLD.kind,OLD.payload,OLD.digest,OLD.created_at)
           IS NOT DISTINCT FROM (NEW.event_id,NEW.scope,NEW.traffic,NEW.aggregate_id,NEW.kind,NEW.payload,NEW.digest,NEW.created_at)
           AND OLD.state<>'PUBLISHED' AND NEW.fence>=OLD.fence THEN RETURN NEW;
        END IF;
    END IF;
    RAISE EXCEPTION 'immutable receipt evidence';
END $$;
CREATE TRIGGER frozen_exposure BEFORE UPDATE ON personal_receipt_v1.exposure FOR EACH ROW EXECUTE FUNCTION personal_receipt_v1.guard_evidence();
CREATE TRIGGER frozen_command BEFORE UPDATE ON personal_receipt_v1.command FOR EACH ROW EXECUTE FUNCTION personal_receipt_v1.guard_evidence();
CREATE TRIGGER frozen_fact BEFORE UPDATE ON personal_receipt_v1.fact FOR EACH ROW EXECUTE FUNCTION personal_receipt_v1.guard_evidence();
CREATE TRIGGER frozen_event BEFORE UPDATE ON personal_receipt_v1.outbox FOR EACH ROW EXECUTE FUNCTION personal_receipt_v1.guard_evidence();
