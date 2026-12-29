CREATE SCHEMA preferences_v1;
COMMENT ON SCHEMA preferences_v1 IS '用户域的受权绑定、偏好和变更事实';

CREATE TABLE preferences_v1.preference_head (
    scope text NOT NULL,
    subject text NOT NULL CHECK (subject ~ '^[a-f0-9]{64}$'),
    source text NOT NULL CHECK (source ~ '^[a-f0-9]{64}$'),
    user_id bigint NOT NULL REFERENCES app_user(user_id) CHECK (user_id>0),
    approval text NOT NULL CHECK (length(approval) BETWEEN 1 AND 120),
    enabled boolean NOT NULL DEFAULT false,
    write_rules boolean NOT NULL DEFAULT false,
    measure boolean NOT NULL DEFAULT false,
    sessions boolean NOT NULL DEFAULT false,
    valid_until timestamptz NOT NULL,
    soft_ttl_seconds int NOT NULL CHECK (soft_ttl_seconds BETWEEN 1 AND 31536000),
    block_ttl_seconds int NOT NULL CHECK (block_ttl_seconds BETWEEN 0 AND 31536000),
    soft_permille int NOT NULL CHECK (soft_permille BETWEEN 1 AND 999),
    revision bigint NOT NULL DEFAULT 0 CHECK (revision>=0),
    updated_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY(scope,subject),
    UNIQUE(scope,user_id)
);
COMMENT ON TABLE preferences_v1.preference_head IS '每个试点主体的有效授权与偏好版本';
COMMENT ON COLUMN preferences_v1.preference_head.scope IS '受权部署范围';
COMMENT ON COLUMN preferences_v1.preference_head.subject IS '登录主体稳定引用';
COMMENT ON COLUMN preferences_v1.preference_head.source IS '当前许可的客户端来源引用';
COMMENT ON COLUMN preferences_v1.preference_head.user_id IS '对应的内部画像用户';
COMMENT ON COLUMN preferences_v1.preference_head.approval IS '授权登记引用';
COMMENT ON COLUMN preferences_v1.preference_head.enabled IS '是否允许本人访问';
COMMENT ON COLUMN preferences_v1.preference_head.write_rules IS '可新增偏好及屏蔽';
COMMENT ON COLUMN preferences_v1.preference_head.measure IS '可接收自然可见及点击';
COMMENT ON COLUMN preferences_v1.preference_head.sessions IS '可签发会话并收集会话事件';
COMMENT ON COLUMN preferences_v1.preference_head.valid_until IS '最迟验权时间';
COMMENT ON COLUMN preferences_v1.preference_head.soft_ttl_seconds IS '软规则有效秒数';
COMMENT ON COLUMN preferences_v1.preference_head.block_ttl_seconds IS '屏蔽有效秒数，零表示持续至撤销';
COMMENT ON COLUMN preferences_v1.preference_head.soft_permille IS '软降权后保留的千分比';
COMMENT ON COLUMN preferences_v1.preference_head.revision IS '偏好命令的最新提交序号';
COMMENT ON COLUMN preferences_v1.preference_head.updated_at IS '最后登记或变更时间';

CREATE TABLE preferences_v1.preference_rule (
    scope text NOT NULL,
    subject text NOT NULL,
    rule_id uuid NOT NULL,
    kind text NOT NULL CHECK (kind IN ('NOT_INTERESTED','LESS_CATEGORY','BLOCK_ITEM')),
    target_type text NOT NULL CHECK (target_type IN ('ITEM','CATEGORY')),
    target_id text NOT NULL CHECK (length(target_id) BETWEEN 1 AND 256),
    active boolean NOT NULL,
    permille int NOT NULL CHECK (permille BETWEEN 0 AND 999),
    created_at timestamptz NOT NULL DEFAULT now(),
    expires_at timestamptz,
    version bigint NOT NULL,
    PRIMARY KEY(scope,subject,rule_id),
    FOREIGN KEY(scope,subject) REFERENCES preferences_v1.preference_head(scope,subject),
    CHECK ((kind='LESS_CATEGORY')=(target_type='CATEGORY')),
    CHECK ((kind='BLOCK_ITEM')=(permille=0))
);
COMMENT ON TABLE preferences_v1.preference_rule IS '可撤销的偏好规则，目标来自已核验的交付';
COMMENT ON COLUMN preferences_v1.preference_rule.scope IS '部署范围';
COMMENT ON COLUMN preferences_v1.preference_rule.subject IS '被授权主体';
COMMENT ON COLUMN preferences_v1.preference_rule.rule_id IS '原始规则号';
COMMENT ON COLUMN preferences_v1.preference_rule.kind IS '偏好种类';
COMMENT ON COLUMN preferences_v1.preference_rule.target_type IS '物品或类目';
COMMENT ON COLUMN preferences_v1.preference_rule.target_id IS '物品号或交付时冻结的公开类目';
COMMENT ON COLUMN preferences_v1.preference_rule.active IS '仍未显式撤销或替换';
COMMENT ON COLUMN preferences_v1.preference_rule.permille IS '生效中的保留千分比，硬屏蔽为零';
COMMENT ON COLUMN preferences_v1.preference_rule.created_at IS '签发时间';
COMMENT ON COLUMN preferences_v1.preference_rule.expires_at IS '可选失效时间';
COMMENT ON COLUMN preferences_v1.preference_rule.version IS '最近变更序号';

CREATE TABLE preferences_v1.preference_command (
    scope text NOT NULL,
    subject text NOT NULL,
    source text NOT NULL,
    command_id uuid NOT NULL,
    intent text NOT NULL CHECK (intent ~ '^[0-9a-f]{64}$'),
    kind text NOT NULL CHECK (kind IN ('NOT_INTERESTED','LESS_CATEGORY','BLOCK_ITEM','REVOKE')),
    rule_id uuid NOT NULL,
    version bigint NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY(scope,subject,command_id),
    UNIQUE(scope,subject,version),
    FOREIGN KEY(scope,subject,rule_id) REFERENCES preferences_v1.preference_rule(scope,subject,rule_id)
);
COMMENT ON TABLE preferences_v1.preference_command IS '偏好命令不可变回执';
COMMENT ON COLUMN preferences_v1.preference_command.scope IS '部署范围';
COMMENT ON COLUMN preferences_v1.preference_command.subject IS '本人主体';
COMMENT ON COLUMN preferences_v1.preference_command.source IS '提交时获准的客户端';
COMMENT ON COLUMN preferences_v1.preference_command.command_id IS '客户端操作号';
COMMENT ON COLUMN preferences_v1.preference_command.intent IS '规范化意图摘要';
COMMENT ON COLUMN preferences_v1.preference_command.kind IS '操作类型';
COMMENT ON COLUMN preferences_v1.preference_command.rule_id IS '被创建、延续或撤销的规则';
COMMENT ON COLUMN preferences_v1.preference_command.version IS '成功提交的偏好版本';
COMMENT ON COLUMN preferences_v1.preference_command.created_at IS '完成时间';

CREATE TABLE preferences_v1.preference_outbox (
    event_id uuid PRIMARY KEY,
    scope text NOT NULL,
    subject text NOT NULL,
    version bigint NOT NULL,
    command_id uuid NOT NULL,
    occurred_at timestamptz NOT NULL DEFAULT now(),
    published_at timestamptz,
    UNIQUE(scope,subject,version),
    FOREIGN KEY(scope,subject,command_id) REFERENCES preferences_v1.preference_command(scope,subject,command_id)
);
COMMENT ON TABLE preferences_v1.preference_outbox IS '与规则同事务的版本失效通知，消费者回源读取完整有效集合';
COMMENT ON COLUMN preferences_v1.preference_outbox.event_id IS '不随投递重试变化的事件号';
COMMENT ON COLUMN preferences_v1.preference_outbox.scope IS '部署范围';
COMMENT ON COLUMN preferences_v1.preference_outbox.subject IS '偏好聚合引用';
COMMENT ON COLUMN preferences_v1.preference_outbox.version IS '需要重新读取的最小版本';
COMMENT ON COLUMN preferences_v1.preference_outbox.command_id IS '原命令号';
COMMENT ON COLUMN preferences_v1.preference_outbox.occurred_at IS '事件发生时刻';
COMMENT ON COLUMN preferences_v1.preference_outbox.published_at IS '收到投递确认的时刻';

CREATE TABLE preferences_v1.preference_access (
    audit_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    scope text NOT NULL,
    subject text NOT NULL,
    source text NOT NULL,
    operation text NOT NULL,
    allowed boolean NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT now()
);
COMMENT ON TABLE preferences_v1.preference_access IS '不包含原始声明和兴趣明文的授权审计';
COMMENT ON COLUMN preferences_v1.preference_access.audit_id IS '审计号';
COMMENT ON COLUMN preferences_v1.preference_access.scope IS '部署范围';
COMMENT ON COLUMN preferences_v1.preference_access.subject IS '主体引用';
COMMENT ON COLUMN preferences_v1.preference_access.source IS '应用来源';
COMMENT ON COLUMN preferences_v1.preference_access.operation IS '请求的受限操作';
COMMENT ON COLUMN preferences_v1.preference_access.allowed IS '绑定校验结果';
COMMENT ON COLUMN preferences_v1.preference_access.recorded_at IS '服务端时间';

CREATE UNIQUE INDEX one_active_target ON preferences_v1.preference_rule(scope,subject,kind,target_type,target_id) WHERE active;
CREATE INDEX active_rules ON preferences_v1.preference_rule(scope,subject,version DESC) WHERE active;
CREATE INDEX pending_preference ON preferences_v1.preference_outbox(occurred_at) WHERE published_at IS NULL;
