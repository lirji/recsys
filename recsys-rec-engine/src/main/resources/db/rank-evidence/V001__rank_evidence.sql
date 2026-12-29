-- 仅在单范围隔离试点数据库执行，禁止将旧交付当作可见曝光。
CREATE TABLE rank_delivery_evidence (
    exposure_id varchar(128) PRIMARY KEY,
    experiment_version text,
    requested text NOT NULL,
    served text NOT NULL,
    reason text NOT NULL,
    artifact text,
    recorded_at timestamptz NOT NULL DEFAULT now()
);
COMMENT ON TABLE rank_delivery_evidence IS '隔离交付实际排序路径，仅用于诊断';
COMMENT ON COLUMN rank_delivery_evidence.exposure_id IS '交付唯一号，对应旧曝光记录';
COMMENT ON COLUMN rank_delivery_evidence.experiment_version IS '请求冻结实验版本，缺失不得回填';
COMMENT ON COLUMN rank_delivery_evidence.requested IS '原请求排序策略';
COMMENT ON COLUMN rank_delivery_evidence.served IS '实际执行排序策略';
COMMENT ON COLUMN rank_delivery_evidence.reason IS '路由选择原因';
COMMENT ON COLUMN rank_delivery_evidence.artifact IS '规则构建号或已加载模型字节的 SHA256';
COMMENT ON COLUMN rank_delivery_evidence.recorded_at IS '诊断记录时间，用于按批准的期限清理';
