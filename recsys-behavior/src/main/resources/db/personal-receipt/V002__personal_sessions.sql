CREATE TABLE personal_receipt_v1.session_owner (
    session_ref uuid PRIMARY KEY,
    scope text NOT NULL,
    traffic text NOT NULL CHECK(traffic IN ('ISOLATED','VERIFIED_VISIBLE')),
    subject text NOT NULL,
    source text NOT NULL,
    device text NOT NULL CHECK(length(device)=64),
    user_id bigint NOT NULL CHECK(user_id>0),
    policy text NOT NULL CHECK(policy='session-v1'),
    generation bigint NOT NULL DEFAULT 1 CHECK(generation BETWEEN 1 AND 202),
    opened_ms bigint NOT NULL,
    idle_ms bigint NOT NULL,
    hard_ms bigint NOT NULL,
    closed boolean NOT NULL DEFAULT false,
    CHECK(hard_ms=opened_ms+1800000 AND idle_ms BETWEEN opened_ms AND hard_ms),
    UNIQUE (scope,subject,source,device,session_ref)
);
COMMENT ON TABLE personal_receipt_v1.session_owner IS '独占来源的服务端会话，主体与设备同时绑定';
COMMENT ON COLUMN personal_receipt_v1.session_owner.session_ref IS '不可猜测的服务端会话号';
COMMENT ON COLUMN personal_receipt_v1.session_owner.scope IS '部署范围';
COMMENT ON COLUMN personal_receipt_v1.session_owner.traffic IS '物理流类型';
COMMENT ON COLUMN personal_receipt_v1.session_owner.subject IS '登录主体引用';
COMMENT ON COLUMN personal_receipt_v1.session_owner.source IS '客户端引用';
COMMENT ON COLUMN personal_receipt_v1.session_owner.device IS '可信登录会话摘要';
COMMENT ON COLUMN personal_receipt_v1.session_owner.user_id IS '授权时的内部用户';
COMMENT ON COLUMN personal_receipt_v1.session_owner.policy IS '冻结兴趣政策';
COMMENT ON COLUMN personal_receipt_v1.session_owner.generation IS '每次有效变更递增';
COMMENT ON COLUMN personal_receipt_v1.session_owner.opened_ms IS '数据库签发时刻毫秒';
COMMENT ON COLUMN personal_receipt_v1.session_owner.idle_ms IS '最迟活动截止毫秒';
COMMENT ON COLUMN personal_receipt_v1.session_owner.hard_ms IS '最晚截止毫秒';
COMMENT ON COLUMN personal_receipt_v1.session_owner.closed IS '关闭后不再开放';

CREATE TABLE personal_receipt_v1.session_command (
    scope text NOT NULL,
    subject text NOT NULL,
    source text NOT NULL,
    device text NOT NULL,
    command_id uuid NOT NULL,
    session_ref uuid NOT NULL,
    action text NOT NULL CHECK (action IN ('OPEN','CLOSE','EVENT')),
    intent text NOT NULL CHECK(length(intent)=64),
    seq int,
    generation bigint NOT NULL,
    created_ms bigint NOT NULL,
    PRIMARY KEY(scope,subject,command_id),
    CHECK((action='EVENT')=(seq IS NOT NULL)),
    FOREIGN KEY(scope,subject,source,device,session_ref) REFERENCES personal_receipt_v1.session_owner(scope,subject,source,device,session_ref) ON DELETE CASCADE
);
COMMENT ON TABLE personal_receipt_v1.session_command IS '会话与会话信号共享的原命令回执';
COMMENT ON COLUMN personal_receipt_v1.session_command.scope IS '部署范围';
COMMENT ON COLUMN personal_receipt_v1.session_command.subject IS '主体引用';
COMMENT ON COLUMN personal_receipt_v1.session_command.source IS '客户端引用';
COMMENT ON COLUMN personal_receipt_v1.session_command.device IS '设备引用';
COMMENT ON COLUMN personal_receipt_v1.session_command.command_id IS '客户端操作号';
COMMENT ON COLUMN personal_receipt_v1.session_command.session_ref IS '服务端会话号';
COMMENT ON COLUMN personal_receipt_v1.session_command.action IS '冻结动作';
COMMENT ON COLUMN personal_receipt_v1.session_command.intent IS '规范请求摘要';
COMMENT ON COLUMN personal_receipt_v1.session_command.seq IS '仅事件需要的序号';
COMMENT ON COLUMN personal_receipt_v1.session_command.generation IS '原受理代次';
COMMENT ON COLUMN personal_receipt_v1.session_command.created_ms IS '服务端受理时刻';

CREATE TABLE personal_receipt_v1.session_signal (
    session_ref uuid NOT NULL REFERENCES personal_receipt_v1.session_owner(session_ref) ON DELETE CASCADE,
    seq int NOT NULL CHECK(seq>0),
    intent text NOT NULL CHECK(length(intent)=64),
    generation bigint NOT NULL,
    item_id bigint NOT NULL CHECK(item_id>0),
    exposure_id uuid NOT NULL,
    category_key text,
    kind text NOT NULL CHECK(kind IN ('CLICK','DWELL','PLAY')),
    occurred_ms bigint NOT NULL,
    duration_ms int NOT NULL CHECK(duration_ms BETWEEN 0 AND 60000),
    received_ms bigint NOT NULL,
    PRIMARY KEY(session_ref,seq),
    UNIQUE(session_ref,generation),
    CHECK((kind='CLICK')=(duration_ms=0))
);
COMMENT ON TABLE personal_receipt_v1.session_signal IS '已验证的可见交付产生的短期兴趣，关闭即删除';
COMMENT ON COLUMN personal_receipt_v1.session_signal.session_ref IS '会话号';
COMMENT ON COLUMN personal_receipt_v1.session_signal.seq IS '客户端单调序号，允许窗口内乱序';
COMMENT ON COLUMN personal_receipt_v1.session_signal.intent IS '规范事件意图';
COMMENT ON COLUMN personal_receipt_v1.session_signal.generation IS '分配的服务端代次';
COMMENT ON COLUMN personal_receipt_v1.session_signal.item_id IS '当次可见内容';
COMMENT ON COLUMN personal_receipt_v1.session_signal.exposure_id IS '可核验的曝光';
COMMENT ON COLUMN personal_receipt_v1.session_signal.category_key IS '冻结类目的域分离摘要';
COMMENT ON COLUMN personal_receipt_v1.session_signal.kind IS '许可事件类型';
COMMENT ON COLUMN personal_receipt_v1.session_signal.occurred_ms IS '有界事件时间';
COMMENT ON COLUMN personal_receipt_v1.session_signal.duration_ms IS '停留区间时长或已播放进度';
COMMENT ON COLUMN personal_receipt_v1.session_signal.received_ms IS '服务端接收时刻';

CREATE UNIQUE INDEX session_single_active ON personal_receipt_v1.session_owner(scope,subject,source,device) WHERE NOT closed;
CREATE INDEX session_cleanup ON personal_receipt_v1.session_owner(scope,idle_ms) WHERE NOT closed;
CREATE INDEX session_purge ON personal_receipt_v1.session_owner(scope,hard_ms) WHERE closed;
CREATE INDEX session_event_ttl ON personal_receipt_v1.outbox(scope,created_at) WHERE kind='SESSION' AND state='PUBLISHED';
