-- 每个进程追加本次探针。实验历史另存不可变绑定，不能用新启动实例的结果改写旧版本。
CREATE TABLE experiment_rank_probe (
    scope text NOT NULL,
    instance text NOT NULL,
    boot uuid NOT NULL,
    version text NOT NULL,
    observed_ms bigint NOT NULL,
    status text NOT NULL CHECK (status IN ('READY','INVALID','ABSENT','WARMING')),
    probe text,
    artifact text,
    PRIMARY KEY(scope,instance,boot,observed_ms),
    FOREIGN KEY(scope,version) REFERENCES experiment_version(scope,version),
    CHECK (status <> 'READY' OR (probe IS NOT NULL AND artifact IS NOT NULL
        AND probe ~ '^[0-9a-f]{64}$' AND artifact ~ '^[0-9a-f]{64}$'))
);
COMMENT ON TABLE experiment_rank_probe IS '各接流进程独立参考分核对历史';
COMMENT ON COLUMN experiment_rank_probe.scope IS '可信部署域';
COMMENT ON COLUMN experiment_rank_probe.instance IS '核准成员名';
COMMENT ON COLUMN experiment_rank_probe.boot IS '进程启动标识，重启后不能沿用旧证明';
COMMENT ON COLUMN experiment_rank_probe.version IS '当前实际装载的实验版本';
COMMENT ON COLUMN experiment_rank_probe.observed_ms IS '数据库记录时间，UTC 毫秒';
COMMENT ON COLUMN experiment_rank_probe.status IS '真实特征与打分门槛状态';
COMMENT ON COLUMN experiment_rank_probe.probe IS '独立参考分、特征版本与模型清单的联合摘要';
COMMENT ON COLUMN experiment_rank_probe.artifact IS '实际执行的模型字节摘要';
CREATE INDEX experiment_rank_probe_recent ON experiment_rank_probe(scope,observed_ms);
CREATE INDEX experiment_rank_probe_success ON experiment_rank_probe(scope,instance,observed_ms DESC) WHERE status='READY';

CREATE TABLE experiment_rank_binding (
    scope text NOT NULL,
    version text NOT NULL,
    probe text NOT NULL CHECK (probe ~ '^[0-9a-f]{64}$'),
    artifact text NOT NULL CHECK (artifact ~ '^[0-9a-f]{64}$'),
    PRIMARY KEY(scope,version),
    FOREIGN KEY(scope,version) REFERENCES experiment_version(scope,version)
);
COMMENT ON TABLE experiment_rank_binding IS '获准实验版本及全成员实际执行证明，只追加';
COMMENT ON COLUMN experiment_rank_binding.scope IS '可信部署域';
COMMENT ON COLUMN experiment_rank_binding.version IS '已冻结的目标实验版本';
COMMENT ON COLUMN experiment_rank_binding.probe IS '该版本必须满足的参考输入与版本组合';
COMMENT ON COLUMN experiment_rank_binding.artifact IS '所有成员共同验收的模型摘要';
