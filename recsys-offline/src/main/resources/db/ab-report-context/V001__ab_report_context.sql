CREATE TABLE ab_report_run (
    scope text not null,
    run_id uuid not null,
    file_name text not null unique,
    source text not null,
    scene text,
    zone text not null,
    cuped_pre_days integer not null default 0 check(cuped_pre_days>=0),
    from_ms bigint not null,
    to_ms bigint not null check(to_ms>from_ms),
    file_digest text not null,
    proof_cutoff timestamptz not null default transaction_timestamp(),
    report_id bigint unique,
    content bytea,
    primary key(scope,run_id), check((content is null)=(report_id is not null))
);
COMMENT ON TABLE ab_report_run IS 'A/B 统计窗口及发布事实';
COMMENT ON COLUMN ab_report_run.scope IS '唯一部署域';
COMMENT ON COLUMN ab_report_run.run_id IS '报表运行身份';
COMMENT ON COLUMN ab_report_run.file_name IS '不可覆盖文件名';
COMMENT ON COLUMN ab_report_run.source IS '行为来源';
COMMENT ON COLUMN ab_report_run.scene IS '场景过滤';
COMMENT ON COLUMN ab_report_run.cuped_pre_days IS 'CUPED 前置天数，不计入实验期';
COMMENT ON COLUMN ab_report_run.zone IS '行为库时区';
COMMENT ON COLUMN ab_report_run.from_ms IS '统计窗口开始毫秒';
COMMENT ON COLUMN ab_report_run.to_ms IS '统计窗口结束毫秒，不含';
COMMENT ON COLUMN ab_report_run.file_digest IS 'CSV 字节摘要';
COMMENT ON COLUMN ab_report_run.proof_cutoff IS '证据读取截止时刻';
COMMENT ON COLUMN ab_report_run.report_id IS '已发布结构化报表编号，空值表示准备完成尚未发布';
COMMENT ON COLUMN ab_report_run.content IS '待发布文件内容，确保崩溃后可复查';

CREATE TABLE ab_report_segment (
    scope text not null,
    run_id uuid not null,
    ordinal integer not null check(ordinal between 1 and 100),
    version text not null,
    from_ms bigint not null,
    to_ms bigint not null check(to_ms>from_ms),
    snapshot jsonb not null,
    digest text not null,
    primary key(scope,run_id,ordinal), foreign key(scope,run_id) references ab_report_run(scope,run_id)
);
COMMENT ON TABLE ab_report_segment IS '不可变的已验证配置片段';
COMMENT ON COLUMN ab_report_segment.scope IS '唯一部署域';
COMMENT ON COLUMN ab_report_segment.run_id IS '报表运行身份';
COMMENT ON COLUMN ab_report_segment.ordinal IS '片段序号';
COMMENT ON COLUMN ab_report_segment.version IS '实验版本';
COMMENT ON COLUMN ab_report_segment.from_ms IS '片段起点';
COMMENT ON COLUMN ab_report_segment.to_ms IS '片段终点，不含';
COMMENT ON COLUMN ab_report_segment.snapshot IS '冻结配置投影';
COMMENT ON COLUMN ab_report_segment.digest IS '引擎配置原文摘要';
CREATE VIEW ab_report_context_v1 AS
SELECT r.scope,r.run_id,r.file_name,r.from_ms,r.to_ms,r.file_digest,r.report_id,
       s.ordinal,s.version,s.from_ms AS segment_from,s.to_ms AS segment_to,s.snapshot
FROM ab_report_run r LEFT JOIN ab_report_segment s USING(scope,run_id)
WHERE r.report_id IS NOT NULL;

CREATE TABLE ab_report_context_audit (
    id bigserial,
    scope text not null,
    actor text not null,
    operation text not null,
    resource text not null,
    accessed_at timestamptz not null default clock_timestamp(),
    primary key(id)
);
COMMENT ON TABLE ab_report_context_audit IS '控制台报表实验上下文读取审计';
COMMENT ON COLUMN ab_report_context_audit.id IS '序号';
COMMENT ON COLUMN ab_report_context_audit.scope IS '可信部署范围';
COMMENT ON COLUMN ab_report_context_audit.actor IS '可信操作主体';
COMMENT ON COLUMN ab_report_context_audit.operation IS '访问类别';
COMMENT ON COLUMN ab_report_context_audit.resource IS '资源标识';
COMMENT ON COLUMN ab_report_context_audit.accessed_at IS '数据库访问时间';
