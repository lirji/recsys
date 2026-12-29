CREATE TABLE personal_delivery_v1.session_usage (
    delivery_id uuid PRIMARY KEY REFERENCES personal_delivery_v1.delivery(delivery_id),
    policy text NOT NULL,
    generation bigint NOT NULL CHECK(generation>0),
    outcome text NOT NULL CHECK(outcome IN ('OFF','MISSING','EMPTY','ACTIVE'))
);
COMMENT ON TABLE personal_delivery_v1.session_usage IS '本次交付实际采用的受权会话版本，不记录会话兴趣明细';
COMMENT ON COLUMN personal_delivery_v1.session_usage.delivery_id IS '原交付号';
COMMENT ON COLUMN personal_delivery_v1.session_usage.policy IS '会话评分政策';
COMMENT ON COLUMN personal_delivery_v1.session_usage.generation IS '读取的权威会话代次';
COMMENT ON COLUMN personal_delivery_v1.session_usage.outcome IS '关闭、无同步快照、无信号或已启用增益';
