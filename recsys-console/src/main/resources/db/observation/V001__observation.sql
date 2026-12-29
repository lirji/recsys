-- 在控制台主库按版本安装，来源投影由受控采集、发布和值班配置任务写入。

CREATE TABLE obs_audit (
    scope text NOT NULL,
    id bigserial NOT NULL,
    actor text NOT NULL,
    operation text NOT NULL,
    resource text NOT NULL,
    command_id uuid,
    before_version text,
    after_version text,
    decision text NOT NULL,
    recorded_at timestamptz DEFAULT clock_timestamp() NOT NULL,
    PRIMARY KEY(scope,id)
);
COMMENT ON TABLE obs_audit IS '受限读取和命令审计';
COMMENT ON COLUMN obs_audit.scope IS '组织和环境作用域';
COMMENT ON COLUMN obs_audit.id IS '审计序号';
COMMENT ON COLUMN obs_audit.actor IS '可信主体';
COMMENT ON COLUMN obs_audit.operation IS '受控动作';
COMMENT ON COLUMN obs_audit.resource IS '资源引用';
COMMENT ON COLUMN obs_audit.command_id IS '原命令号';
COMMENT ON COLUMN obs_audit.before_version IS '原版本';
COMMENT ON COLUMN obs_audit.after_version IS '结果版本';
COMMENT ON COLUMN obs_audit.decision IS '判定结果';
COMMENT ON COLUMN obs_audit.recorded_at IS '数据库记录时间';

CREATE TABLE obs_trace (
    scope text NOT NULL,
    trace_id varchar(32) NOT NULL,
    start_ns bigint NOT NULL,
    end_ns bigint NOT NULL,
    root_id varchar(16) NOT NULL,
    manifest jsonb NOT NULL,
    expires_at timestamptz NOT NULL,
    PRIMARY KEY(scope,trace_id), CHECK(end_ns>=start_ns AND start_ns>=0),
    CHECK(jsonb_typeof(manifest)='object' AND octet_length(manifest::text)<=2097152)
);
COMMENT ON TABLE obs_trace IS '已完成采集且可验证归属的追踪索引';
COMMENT ON COLUMN obs_trace.scope IS '组织和环境作用域';
COMMENT ON COLUMN obs_trace.trace_id IS '非零十六进制追踪号';
COMMENT ON COLUMN obs_trace.start_ns IS '追踪允许起点纳秒';
COMMENT ON COLUMN obs_trace.end_ns IS '追踪允许终点纳秒';
COMMENT ON COLUMN obs_trace.root_id IS '根调用段号';
COMMENT ON COLUMN obs_trace.manifest IS '每段的授权资源、受管服务及安全操作模板';
COMMENT ON COLUMN obs_trace.expires_at IS '索引到期时间';

CREATE TABLE obs_release (
    scope text NOT NULL,
    service text NOT NULL,
    at_ms bigint NOT NULL,
    version text NOT NULL,
    PRIMARY KEY(scope,service,at_ms,version)
);
COMMENT ON TABLE obs_release IS '环境发布成功记录';
COMMENT ON COLUMN obs_release.scope IS '组织和环境作用域';
COMMENT ON COLUMN obs_release.service IS '目标服务';
COMMENT ON COLUMN obs_release.at_ms IS '生效时间毫秒';
COMMENT ON COLUMN obs_release.version IS '部署版本';

CREATE TABLE obs_slo (
    scope text NOT NULL,
    service text NOT NULL,
    metric text NOT NULL,
    from_ms bigint NOT NULL,
    to_ms bigint NOT NULL,
    target double precision NOT NULL,
    eligible bigint NOT NULL,
    good bigint NOT NULL,
    min_coverage double precision NOT NULL,
    PRIMARY KEY(scope,service,metric,to_ms),
    CHECK(from_ms>=0 AND from_ms<to_ms AND good>=0 AND good<=eligible AND eligible<=9007199254740991),
    CHECK(target BETWEEN 0 AND 1 AND min_coverage BETWEEN 0 AND 1)
);
COMMENT ON TABLE obs_slo IS '批准的服务质量目标和同窗统计';
COMMENT ON COLUMN obs_slo.scope IS '组织和环境作用域';
COMMENT ON COLUMN obs_slo.service IS '目标服务';
COMMENT ON COLUMN obs_slo.metric IS '指标组';
COMMENT ON COLUMN obs_slo.from_ms IS '周期起点毫秒';
COMMENT ON COLUMN obs_slo.to_ms IS '周期终点毫秒';
COMMENT ON COLUMN obs_slo.target IS '目标比例';
COMMENT ON COLUMN obs_slo.eligible IS '有效请求数';
COMMENT ON COLUMN obs_slo.good IS '达标请求数';
COMMENT ON COLUMN obs_slo.min_coverage IS '最小认可覆盖率';

CREATE TABLE obs_signal_cursor (
    scope text NOT NULL,
    check_key text NOT NULL,
    slot bigint NOT NULL,
    PRIMARY KEY(scope,check_key)
);
COMMENT ON TABLE obs_signal_cursor IS '同一信号按时隙串行处理';
COMMENT ON COLUMN obs_signal_cursor.scope IS '组织和环境作用域';
COMMENT ON COLUMN obs_signal_cursor.check_key IS '稳定来源与资源指纹';
COMMENT ON COLUMN obs_signal_cursor.slot IS '最近处理的采样或处置时隙';

CREATE TABLE obs_signal (
    scope text NOT NULL,
    check_key text NOT NULL,
    slot bigint NOT NULL,
    at_ms bigint NOT NULL,
    outcome text NOT NULL,
    PRIMARY KEY(scope,check_key,slot)
);
COMMENT ON TABLE obs_signal IS '按时隙去重的诊断信号';
COMMENT ON COLUMN obs_signal.scope IS '组织和环境作用域';
COMMENT ON COLUMN obs_signal.check_key IS '稳定检查键';
COMMENT ON COLUMN obs_signal.slot IS '采样时隙';
COMMENT ON COLUMN obs_signal.at_ms IS '观测时间毫秒';
COMMENT ON COLUMN obs_signal.outcome IS '诊断状态';

CREATE TABLE obs_incident (
    scope text NOT NULL,
    incident_id text NOT NULL,
    check_key text NOT NULL,
    source text NOT NULL,
    severity text NOT NULL,
    state text NOT NULL,
    opened_at bigint NOT NULL,
    last_seen_at bigint NOT NULL,
    assignee text,
    assignee_label text,
    version text NOT NULL,
    PRIMARY KEY(scope,incident_id),
    FOREIGN KEY(scope,check_key) REFERENCES obs_signal_cursor,
    CHECK(state IN ('OPEN','ACKNOWLEDGED','RESOLVED') AND last_seen_at>=opened_at),
    CHECK(source IN ('service','latency','data-quality') AND severity IN ('WARN','ERROR'))
);
COMMENT ON TABLE obs_incident IS '可处置的持久事件';
COMMENT ON COLUMN obs_incident.scope IS '组织和环境作用域';
COMMENT ON COLUMN obs_incident.incident_id IS '事件号';
COMMENT ON COLUMN obs_incident.check_key IS '检查键和值班资源';
COMMENT ON COLUMN obs_incident.source IS '来源代号';
COMMENT ON COLUMN obs_incident.severity IS '级别';
COMMENT ON COLUMN obs_incident.state IS '处置状态';
COMMENT ON COLUMN obs_incident.opened_at IS '首次观测毫秒';
COMMENT ON COLUMN obs_incident.last_seen_at IS '最近观测毫秒';
COMMENT ON COLUMN obs_incident.assignee IS '当前处理人主体';
COMMENT ON COLUMN obs_incident.assignee_label IS '受控显示名';
COMMENT ON COLUMN obs_incident.version IS '处置版本';
CREATE UNIQUE INDEX obs_live ON obs_incident(scope,check_key) WHERE state<>'RESOLVED';
CREATE INDEX obs_order ON obs_incident(scope,check_key,last_seen_at DESC,incident_id);

CREATE TABLE obs_duty (
    scope text NOT NULL,
    check_key text NOT NULL,
    member_id text NOT NULL,
    actor text NOT NULL,
    label text NOT NULL,
    PRIMARY KEY(scope,check_key,member_id), UNIQUE(scope,check_key,actor)
);
COMMENT ON TABLE obs_duty IS '值班人员受控映射';
COMMENT ON COLUMN obs_duty.scope IS '组织和环境作用域';
COMMENT ON COLUMN obs_duty.check_key IS '检查键';
COMMENT ON COLUMN obs_duty.member_id IS '对外候选编号';
COMMENT ON COLUMN obs_duty.actor IS '授权平台主体';
COMMENT ON COLUMN obs_duty.label IS '批准的脱敏显示名称';

CREATE TABLE obs_command (
    scope text NOT NULL,
    command_id uuid NOT NULL,
    incident_id text NOT NULL,
    actor text NOT NULL,
    action text NOT NULL,
    expected_version text NOT NULL,
    assignee_id text,
    state text NOT NULL,
    version text NOT NULL,
    created_at timestamptz DEFAULT clock_timestamp() NOT NULL,
    finished_at timestamptz,
    PRIMARY KEY(scope,command_id), FOREIGN KEY(scope,incident_id) REFERENCES obs_incident,
    CHECK(state IN ('PENDING','COMPLETED','REJECTED'))
);
COMMENT ON TABLE obs_command IS '事件命令和不可变终态';
COMMENT ON COLUMN obs_command.scope IS '组织和环境作用域';
COMMENT ON COLUMN obs_command.command_id IS '命令号';
COMMENT ON COLUMN obs_command.incident_id IS '事件号';
COMMENT ON COLUMN obs_command.actor IS '原主体';
COMMENT ON COLUMN obs_command.action IS '命令类型';
COMMENT ON COLUMN obs_command.expected_version IS '期望版本';
COMMENT ON COLUMN obs_command.assignee_id IS '移交目标代号';
COMMENT ON COLUMN obs_command.state IS '回执状态';
COMMENT ON COLUMN obs_command.version IS '回执版本';
COMMENT ON COLUMN obs_command.created_at IS '接收时刻';
COMMENT ON COLUMN obs_command.finished_at IS '终态时刻';

CREATE TABLE obs_timeline (
    scope text NOT NULL,
    incident_id text NOT NULL,
    seq bigserial NOT NULL,
    at_ms bigint NOT NULL,
    action text NOT NULL,
    actor_label text NOT NULL,
    command_id uuid,
    PRIMARY KEY(scope,incident_id,seq), UNIQUE(scope,command_id),
    FOREIGN KEY(scope,incident_id) REFERENCES obs_incident, FOREIGN KEY(scope,command_id) REFERENCES obs_command
);
COMMENT ON TABLE obs_timeline IS '仅追加的处置历史';
COMMENT ON COLUMN obs_timeline.scope IS '组织和环境作用域';
COMMENT ON COLUMN obs_timeline.incident_id IS '事件号';
COMMENT ON COLUMN obs_timeline.seq IS '时间线序号';
COMMENT ON COLUMN obs_timeline.at_ms IS '动作毫秒';
COMMENT ON COLUMN obs_timeline.action IS '动作代号';
COMMENT ON COLUMN obs_timeline.actor_label IS '脱敏操作者';
COMMENT ON COLUMN obs_timeline.command_id IS '可回查命令';

CREATE TABLE obs_log (
    scope text NOT NULL,
    incident_id text NOT NULL,
    at_ms bigint NOT NULL,
    seq bigserial NOT NULL,
    service text NOT NULL,
    level text NOT NULL,
    summary_code text NOT NULL,
    trace_id varchar(32),
    PRIMARY KEY(scope,incident_id,at_ms,seq), FOREIGN KEY(scope,incident_id) REFERENCES obs_incident,
    CHECK(level IN ('INFO','WARN','ERROR'))
);
COMMENT ON TABLE obs_log IS '已核对事件归属的日志分类投影';
COMMENT ON COLUMN obs_log.scope IS '组织和环境作用域';
COMMENT ON COLUMN obs_log.incident_id IS '事件号';
COMMENT ON COLUMN obs_log.at_ms IS '记录毫秒';
COMMENT ON COLUMN obs_log.seq IS '日志序号';
COMMENT ON COLUMN obs_log.service IS '受控服务';
COMMENT ON COLUMN obs_log.level IS '日志级别';
COMMENT ON COLUMN obs_log.summary_code IS '摘要字典代号';
COMMENT ON COLUMN obs_log.trace_id IS '授权后可返回的追踪号';

CREATE TABLE obs_feed (
    scope text NOT NULL,
    source text NOT NULL,
    resource text NOT NULL,
    valid_until timestamptz NOT NULL,
    PRIMARY KEY(scope,source,resource)
);
COMMENT ON TABLE obs_feed IS '已获批准且正在同步的外部数据源';
COMMENT ON COLUMN obs_feed.scope IS '组织和环境作用域';
COMMENT ON COLUMN obs_feed.source IS '来源代号，release 或 logs';
COMMENT ON COLUMN obs_feed.resource IS '发布服务或值班检查键';
COMMENT ON COLUMN obs_feed.valid_until IS '上游确认有效的截止时刻，过期后不得把缺失当作空数据';
