CREATE TABLE personal_image_command (
 scope text NOT NULL,
 subject text NOT NULL,
 source text NOT NULL,
 device text NOT NULL,
 command_id uuid NOT NULL,
 ref uuid NOT NULL,
 state text NOT NULL,
 pin text NOT NULL,
 pattern_hash text NOT NULL,
 expires_ms bigint NOT NULL,
 PRIMARY KEY(scope,subject,source,device,command_id),
 UNIQUE(scope,ref),
 CHECK((state='READY' AND pattern_hash ~ '^[a-f0-9]{64}$' AND pin ~ '^[a-f0-9]{64}$')
    OR (state IN ('EXPIRED','DELETED') AND pattern_hash='' AND pin=''))
);
COMMENT ON TABLE personal_image_command IS '隔离样板短时引用及删除墓碑，禁止存储图像或向量';
COMMENT ON COLUMN personal_image_command.scope IS '独占演练范围';
COMMENT ON COLUMN personal_image_command.subject IS '用户引用';
COMMENT ON COLUMN personal_image_command.source IS '客户端引用';
COMMENT ON COLUMN personal_image_command.device IS '会话引用';
COMMENT ON COLUMN personal_image_command.command_id IS '幂等请求号';
COMMENT ON COLUMN personal_image_command.ref IS '检索引用';
COMMENT ON COLUMN personal_image_command.state IS '临时状态';
COMMENT ON COLUMN personal_image_command.pin IS '批准清单版本';
COMMENT ON COLUMN personal_image_command.pattern_hash IS '批准的合成样板摘要，终态清空';
COMMENT ON COLUMN personal_image_command.expires_ms IS '按数据库时间到期的毫秒时刻';
