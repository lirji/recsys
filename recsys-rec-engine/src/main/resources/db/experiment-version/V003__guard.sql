CREATE TABLE experiment_guard (
 scope text NOT NULL, baseline text NOT NULL, target_digest text NOT NULL,
 approval text NOT NULL CHECK(approval ~ '^[A-Za-z0-9_-]{1,64}$'),
 mature bigint NOT NULL CHECK(mature>=0), minimum bigint NOT NULL CHECK(minimum>0),
 breached boolean NOT NULL, expires_at timestamptz NOT NULL,
 PRIMARY KEY(scope,baseline), FOREIGN KEY(scope,baseline) REFERENCES experiment_version(scope,version)
);
COMMENT ON TABLE experiment_guard IS '实验风控方写入的单一有效审批，引擎只读';
COMMENT ON COLUMN experiment_guard.scope IS '组织';
COMMENT ON COLUMN experiment_guard.baseline IS '审批时的当前版本';
COMMENT ON COLUMN experiment_guard.target_digest IS '批准的完整目标配置摘要';
COMMENT ON COLUMN experiment_guard.approval IS '审批依据编号';
COMMENT ON COLUMN experiment_guard.mature IS '成熟样本数';
COMMENT ON COLUMN experiment_guard.minimum IS '最低样本数';
COMMENT ON COLUMN experiment_guard.breached IS '任一保护指标触发停止';
COMMENT ON COLUMN experiment_guard.expires_at IS '证据失效时刻';
