CREATE TABLE experiment_version (
    scope text not null,
    version text not null,
    revision bigint not null check(revision>0),
    parent text,
    rollback_from text,
    command_id uuid,
    effective_at timestamptz not null default clock_timestamp(),
    payload text not null,
    digest text not null,
    snapshot jsonb not null,
    primary key(scope,version), unique(scope,revision), unique(scope,command_id)
);
COMMENT ON TABLE experiment_version IS '实验不可变配置历史';
COMMENT ON COLUMN experiment_version.scope IS '可信部署域';
COMMENT ON COLUMN experiment_version.version IS '配置版本号';
COMMENT ON COLUMN experiment_version.revision IS '严格递增发布序号';
COMMENT ON COLUMN experiment_version.parent IS '前一版本';
COMMENT ON COLUMN experiment_version.rollback_from IS '回滚目标版本';
COMMENT ON COLUMN experiment_version.command_id IS '首版导入不关联命令';
COMMENT ON COLUMN experiment_version.effective_at IS '配置事务逻辑发布时间';
COMMENT ON COLUMN experiment_version.payload IS '有序完整基线与覆盖';
COMMENT ON COLUMN experiment_version.digest IS '原文校验摘要';
COMMENT ON COLUMN experiment_version.snapshot IS '授权查询专用配置投影';

CREATE TABLE experiment_head (
    scope text not null,
    version text not null,
    revision bigint not null check(revision>0),
    writable boolean not null default false,
    primary key(scope), foreign key(scope,version) references experiment_version(scope,version)
);
COMMENT ON TABLE experiment_head IS '实验配置唯一写入口';
COMMENT ON COLUMN experiment_head.scope IS '可信部署域';
COMMENT ON COLUMN experiment_head.version IS '配置版本号';
COMMENT ON COLUMN experiment_head.revision IS '严格递增发布序号';
COMMENT ON COLUMN experiment_head.writable IS '数据库层审批后独立放开新命令';

CREATE TABLE experiment_command (
    scope text not null,
    command_id uuid not null,
    actor text not null,
    intent text not null,
    action text not null,
    expected text not null,
    previous text not null,
    version text not null,
    state text not null check(state in ('COMPLETED','REJECTED')),
    finished_at timestamptz not null default clock_timestamp(),
    primary key(scope,command_id), foreign key(scope,version) references experiment_version(scope,version)
);
COMMENT ON TABLE experiment_command IS '实验命令终态及审计';
COMMENT ON COLUMN experiment_command.scope IS '可信部署域';
COMMENT ON COLUMN experiment_command.command_id IS '原命令编号';
COMMENT ON COLUMN experiment_command.actor IS '可信操作主体';
COMMENT ON COLUMN experiment_command.intent IS '规范化意图摘要';
COMMENT ON COLUMN experiment_command.action IS '操作代码';
COMMENT ON COLUMN experiment_command.expected IS '提交者期望版本';
COMMENT ON COLUMN experiment_command.previous IS '判定时实际版本';
COMMENT ON COLUMN experiment_command.version IS '配置版本号';
COMMENT ON COLUMN experiment_command.state IS '终态';
COMMENT ON COLUMN experiment_command.finished_at IS '终态判定时间';

CREATE TABLE experiment_membership (
    scope text not null,
    epoch uuid not null,
    members text[] not null check(cardinality(members)>0),
    from_ms bigint not null,
    to_ms bigint not null check(to_ms>from_ms),
    max_gap_ms int not null check(max_gap_ms between 1 and 60000),
    primary key(scope,epoch)
);
COMMENT ON TABLE experiment_membership IS '受控部署实例清单，禁止同域时间交叠';
COMMENT ON COLUMN experiment_membership.scope IS '可信部署域';
COMMENT ON COLUMN experiment_membership.epoch IS '接流批次';
COMMENT ON COLUMN experiment_membership.members IS '该批全部接流实例的唯一标识';
COMMENT ON COLUMN experiment_membership.from_ms IS '批次起点，UTC毫秒';
COMMENT ON COLUMN experiment_membership.to_ms IS '批次终点，不包含，UTC毫秒';
COMMENT ON COLUMN experiment_membership.max_gap_ms IS '允许的最大观测间距';

CREATE TABLE experiment_applied (
    scope text not null,
    instance text not null,
    boot uuid not null,
    version text not null,
    at_ms bigint not null default floor(extract(epoch from clock_timestamp())*1000)::bigint,
    primary key(scope,instance,boot,at_ms), foreign key(scope,version) references experiment_version(scope,version)
);
COMMENT ON TABLE experiment_applied IS '各进程生效证明锚点';
COMMENT ON COLUMN experiment_applied.scope IS '可信部署域';
COMMENT ON COLUMN experiment_applied.instance IS '已登记的实例标识';
COMMENT ON COLUMN experiment_applied.boot IS '进程启动标识';
COMMENT ON COLUMN experiment_applied.version IS '配置版本号';
COMMENT ON COLUMN experiment_applied.at_ms IS '数据库观测时刻';
CREATE INDEX experiment_observation_time ON experiment_applied(scope,at_ms);

-- 每个成员只在同一进程相邻两次确认之间提供证据。出现缺口、重启、混合版本或交叠清单时保守留空。
CREATE VIEW experiment_effective_v1 AS
WITH samples AS (
 SELECT a.*,m.epoch,m.members,m.max_gap_ms,
   lead(a.at_ms) OVER part AS until_ms,lead(a.version) OVER part AS next_version,
   lead(a.boot) OVER part AS next_boot
 FROM experiment_applied a JOIN experiment_membership m ON a.scope=m.scope
 AND a.at_ms>=m.from_ms AND a.at_ms<m.to_ms
 WHERE NOT EXISTS(SELECT 1 FROM experiment_membership b WHERE b.scope=m.scope AND b.epoch<>m.epoch
    AND b.from_ms<m.to_ms AND b.to_ms>m.from_ms)
 AND NOT EXISTS(SELECT 1 FROM experiment_applied extra WHERE extra.scope=m.scope
    AND extra.at_ms>=m.from_ms AND extra.at_ms<m.to_ms AND NOT(extra.instance=ANY(m.members)))
 WINDOW part AS (PARTITION BY a.scope,m.epoch,a.instance ORDER BY a.at_ms,a.boot)
), spans AS (
 SELECT * FROM samples WHERE next_version=version AND next_boot=boot AND until_ms>at_ms
 AND until_ms-at_ms<=max_gap_ms AND instance=ANY(members)
), edges AS (
 SELECT scope,epoch,version,cardinality(members) AS required,at_ms AS t,1 AS delta FROM spans
 UNION ALL SELECT scope,epoch,version,cardinality(members),until_ms,-1 FROM spans
), windows AS (
 SELECT scope,epoch,version,required,t,lead(t) OVER part AS u,sum(sum(delta)) OVER part AS active
 FROM edges GROUP BY scope,epoch,version,required,t
 WINDOW part AS (PARTITION BY scope,epoch,version ORDER BY t)
), grouped AS (
 SELECT scope,version,unnest(range_agg(int8range(t,u,'[)'))) AS period
 FROM windows WHERE active=required AND u>t GROUP BY scope,version
)
SELECT g.scope,g.version,lower(g.period) AS from_ms,upper(g.period) AS to_ms,v.snapshot,v.digest
FROM grouped g JOIN experiment_version v USING(scope,version);

CREATE TABLE experiment_read_audit (
    id bigserial,
    scope text not null,
    actor text not null,
    operation text not null,
    resource text not null,
    accessed_at timestamptz not null default clock_timestamp(),
    primary key(id)
);
COMMENT ON TABLE experiment_read_audit IS '实验管理敏感读取审计';
COMMENT ON COLUMN experiment_read_audit.id IS '序号';
COMMENT ON COLUMN experiment_read_audit.scope IS '可信部署范围';
COMMENT ON COLUMN experiment_read_audit.actor IS '可信操作主体';
COMMENT ON COLUMN experiment_read_audit.operation IS '访问类别';
COMMENT ON COLUMN experiment_read_audit.resource IS '资源标识';
COMMENT ON COLUMN experiment_read_audit.accessed_at IS '数据库访问时间';
