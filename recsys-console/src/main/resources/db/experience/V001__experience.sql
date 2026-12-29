CREATE TABLE experience_policy (
    scope text NOT NULL,
    version text NOT NULL CHECK (version ~ '^[A-Za-z0-9_.-]{1,64}$'),
    approval_ref text NOT NULL CHECK (length(trim(approval_ref)) > 0),
    build text NOT NULL CHECK (build ~ '^[A-Za-z0-9][A-Za-z0-9_.-]{0,47}$'),
    state text NOT NULL CHECK (state IN ('ACTIVE','PAUSED','REVOKED')),
    can_read boolean NOT NULL DEFAULT false,
    valid_from timestamptz NOT NULL,
    valid_until timestamptz NOT NULL CHECK (valid_until>valid_from),
    delete_by timestamptz NOT NULL CHECK (delete_by>=valid_until),
    retention_minutes integer NOT NULL CHECK (retention_minutes>0),
    rate numeric NOT NULL CHECK (rate>0 AND rate<=1),
    byte_limit integer NOT NULL CHECK (byte_limit BETWEEN 1 AND 32768),
    build_limit integer NOT NULL CHECK (build_limit>0),
    actor_limit integer NOT NULL CHECK (actor_limit>0 AND actor_limit<=build_limit),
    routes text NOT NULL,
    metrics text NOT NULL,
    threshold_unit text NOT NULL CHECK (threshold_unit='EVENTS'),
    min_events integer NOT NULL CHECK (min_events>0),
    purge_grace_minutes integer NOT NULL DEFAULT 0 CHECK (purge_grace_minutes>=0),
    lock_epoch bigint NOT NULL DEFAULT 0,
    PRIMARY KEY(scope,build), UNIQUE(scope,version,build)
);
COMMENT ON COLUMN experience_policy.lock_epoch IS '仅授予此列 UPDATE 以支持行锁，禁止应用更新审批字段';
COMMENT ON COLUMN experience_policy.purge_grace_minutes IS '批准的物理清理最大延迟分钟数';
COMMENT ON TABLE experience_policy IS '已审批的体验构建政策，应用只读';
COMMENT ON COLUMN experience_policy.scope IS '单组织部署范围';
COMMENT ON COLUMN experience_policy.version IS '批准版本';
COMMENT ON COLUMN experience_policy.approval_ref IS '外部批准记录引用';
COMMENT ON COLUMN experience_policy.build IS '唯一构建号，变更口径必须换号';
COMMENT ON COLUMN experience_policy.state IS '接收状态';
COMMENT ON COLUMN experience_policy.can_read IS '是否批准聚合查看';
COMMENT ON COLUMN experience_policy.valid_from IS '政策起点';
COMMENT ON COLUMN experience_policy.valid_until IS '接收截止时间';
COMMENT ON COLUMN experience_policy.delete_by IS '最迟删除时刻';
COMMENT ON COLUMN experience_policy.retention_minutes IS '获准保留分钟数';
COMMENT ON COLUMN experience_policy.rate IS '会话抽样比例';
COMMENT ON COLUMN experience_policy.byte_limit IS '单批最大字节数';
COMMENT ON COLUMN experience_policy.build_limit IS '每构建每分钟样本上限';
COMMENT ON COLUMN experience_policy.actor_limit IS '单实例每主体每分钟样本上限';
COMMENT ON COLUMN experience_policy.routes IS '获准模板的逗号分隔列表';
COMMENT ON COLUMN experience_policy.metrics IS '获准指标的逗号分隔列表';
COMMENT ON COLUMN experience_policy.threshold_unit IS '仅支持经过批准的事件数量口径';
COMMENT ON COLUMN experience_policy.min_events IS '可见分组最小样本数';
CREATE TABLE experience_minute (
    scope text NOT NULL,
    version text NOT NULL,
    build text NOT NULL,
    minute_ms bigint NOT NULL CHECK (minute_ms%60000=0),
    route_template text NOT NULL,
    metric text NOT NULL,
    value_bucket text NOT NULL,
    result_class text NOT NULL,
    device_class text NOT NULL,
    samples bigint NOT NULL CHECK (samples>0),
    expires_at timestamptz NOT NULL,
    PRIMARY KEY(scope,build,minute_ms,route_template,metric,value_bucket,result_class,device_class), FOREIGN KEY(scope,version,build) REFERENCES experience_policy(scope,version,build)
);
COMMENT ON TABLE experience_minute IS '浏览器体验分桶计数，不接收个人标识';
COMMENT ON COLUMN experience_minute.scope IS '部署范围';
COMMENT ON COLUMN experience_minute.version IS '接收时批准版本';
COMMENT ON COLUMN experience_minute.build IS '构建标识';
COMMENT ON COLUMN experience_minute.minute_ms IS '接收分钟的 UTC 毫秒起点';
COMMENT ON COLUMN experience_minute.route_template IS '路由模板';
COMMENT ON COLUMN experience_minute.metric IS '指标代号';
COMMENT ON COLUMN experience_minute.value_bucket IS '数值分桶';
COMMENT ON COLUMN experience_minute.result_class IS '结果分类';
COMMENT ON COLUMN experience_minute.device_class IS '设备类别';
COMMENT ON COLUMN experience_minute.samples IS '样本数';
COMMENT ON COLUMN experience_minute.expires_at IS '首次写入的到期上界';
CREATE INDEX experience_expiration ON experience_minute(scope,expires_at);
