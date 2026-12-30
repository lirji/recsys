CREATE TABLE ml_version (
 scope varchar(48) NOT NULL,
 kind text NOT NULL,
 resource text NOT NULL,
 version text NOT NULL,
 strategy text NOT NULL,
 target text NOT NULL,
 manifest text NOT NULL,
 state text default 'REGISTERED' NOT NULL,
 revision bigint default 0 NOT NULL,
 validator text default '' NOT NULL,
 reviewer text default '' NOT NULL,
 approval text default '' NOT NULL,
 previous text default '' NOT NULL,
 registered_at timestamptz default clock_timestamp() NOT NULL,
 PRIMARY KEY(scope,kind,resource,version),
 CHECK(kind IN ('models','features') AND octet_length(manifest)<=65536),
 CHECK(resource ~ '^[a-zA-Z0-9_-]{1,48}$' AND version ~ '^[a-zA-Z0-9_-]{1,48}$'
 AND strategy ~ '^[a-zA-Z0-9_-]{1,48}$' AND target ~ '^[a-zA-Z0-9_-]{1,48}$')
);
COMMENT ON TABLE ml_version IS '受控导入的不可变清单及控制台阶段';
COMMENT ON COLUMN ml_version.scope IS '部署范围';
COMMENT ON COLUMN ml_version.kind IS '目录类型';
COMMENT ON COLUMN ml_version.resource IS '资源编码';
COMMENT ON COLUMN ml_version.version IS '登记版本';
COMMENT ON COLUMN ml_version.strategy IS '排序策略';
COMMENT ON COLUMN ml_version.target IS '部署目标';
COMMENT ON COLUMN ml_version.manifest IS '原始清单，登记后禁止修改';
COMMENT ON COLUMN ml_version.state IS '已核对的阶段';
COMMENT ON COLUMN ml_version.revision IS '并发修订号';
COMMENT ON COLUMN ml_version.validator IS '校验人';
COMMENT ON COLUMN ml_version.reviewer IS '批准人';
COMMENT ON COLUMN ml_version.approval IS '绑定的批准单号';
COMMENT ON COLUMN ml_version.previous IS '被替换的完整版本摘要';
COMMENT ON COLUMN ml_version.registered_at IS '登记时间';

CREATE TABLE ml_evidence (
 scope varchar(48) NOT NULL,
 kind text NOT NULL,
 resource text NOT NULL,
 version text NOT NULL,
 proof text NOT NULL,
 expires_at timestamptz NOT NULL,
 revoked boolean default false NOT NULL,
 PRIMARY KEY(scope,kind,resource,version),
 FOREIGN KEY(scope,kind,resource,version) REFERENCES ml_version(scope,kind,resource,version),
 CHECK(octet_length(proof)<=65536)
);
COMMENT ON TABLE ml_evidence IS '由独立核验方维护的当前证据';
COMMENT ON COLUMN ml_evidence.scope IS '部署范围';
COMMENT ON COLUMN ml_evidence.kind IS '目录类型';
COMMENT ON COLUMN ml_evidence.resource IS '资源编码';
COMMENT ON COLUMN ml_evidence.version IS '登记版本';
COMMENT ON COLUMN ml_evidence.proof IS '按阶段和修订绑定的核验记录';
COMMENT ON COLUMN ml_evidence.expires_at IS '核验及批准到期时间';
COMMENT ON COLUMN ml_evidence.revoked IS '批准或证据已撤回';

CREATE TABLE ml_command (
 scope varchar(48) NOT NULL,
 command_id uuid NOT NULL,
 actor text NOT NULL,
 kind text NOT NULL,
 payload text NOT NULL,
 state text NOT NULL,
 revision bigint NOT NULL,
 created_at timestamptz default clock_timestamp() NOT NULL,
 PRIMARY KEY(scope,command_id)
);
COMMENT ON TABLE ml_command IS '管理阶段命令与结果回执';
COMMENT ON COLUMN ml_command.scope IS '部署范围';
COMMENT ON COLUMN ml_command.command_id IS '幂等命令号';
COMMENT ON COLUMN ml_command.actor IS '发起主体';
COMMENT ON COLUMN ml_command.kind IS '目录类型';
COMMENT ON COLUMN ml_command.payload IS '规范化命令';
COMMENT ON COLUMN ml_command.state IS '完成后的阶段';
COMMENT ON COLUMN ml_command.revision IS '完成后的修订号';
COMMENT ON COLUMN ml_command.created_at IS '生效时间';
CREATE UNIQUE INDEX ml_one_active ON ml_version(scope,kind,strategy,target) WHERE state='ACTIVE';
CREATE UNIQUE INDEX ml_one_pending ON ml_version(scope,kind,strategy,target)
 WHERE state IN ('SHADOW','CANARY','BACKFILLED','COMPARED');
