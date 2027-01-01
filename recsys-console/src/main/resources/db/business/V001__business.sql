-- 单组织主库。关闭写入口时保留列、回执和交付门禁。
ALTER TABLE item ADD COLUMN console_live boolean NOT NULL DEFAULT true,
 ADD COLUMN console_version bigint NOT NULL DEFAULT 0;
COMMENT ON COLUMN item.console_live IS '内容权威交付许可';
COMMENT ON COLUMN item.console_version IS '管理版本，0 为迁移前基线';
ALTER TABLE app_user ADD COLUMN interest_version bigint NOT NULL DEFAULT 0;
COMMENT ON COLUMN app_user.interest_version IS '兴趣条件写版本';

CREATE TABLE business_deployment (
 singleton boolean PRIMARY KEY DEFAULT true CHECK(singleton), scope text NOT NULL UNIQUE
);
COMMENT ON TABLE business_deployment IS '由迁移账号绑定唯一组织，应用账号只读';
COMMENT ON COLUMN business_deployment.singleton IS '仅允许一行';
COMMENT ON COLUMN business_deployment.scope IS '必须与部署集成范围完全一致';
CREATE TABLE business_receipt (
 scope text NOT NULL REFERENCES business_deployment(scope), actor text NOT NULL, command_id uuid NOT NULL,
 intent jsonb NOT NULL, result jsonb NOT NULL, changed_at timestamptz NOT NULL DEFAULT clock_timestamp(),
 PRIMARY KEY(scope,actor,command_id)
);
COMMENT ON TABLE business_receipt IS '业务命令与脱敏审计依据';
COMMENT ON COLUMN business_receipt.scope IS '部署组织范围';
COMMENT ON COLUMN business_receipt.actor IS '受理主体';
COMMENT ON COLUMN business_receipt.command_id IS '原始命令号';
COMMENT ON COLUMN business_receipt.intent IS '去重意图，仅服务端核对';
COMMENT ON COLUMN business_receipt.result IS '动作、对象、版本与结果摘要';
COMMENT ON COLUMN business_receipt.changed_at IS '变更时间';

CREATE TABLE business_batch (
 scope text NOT NULL REFERENCES business_deployment(scope), ref text NOT NULL, kind text NOT NULL CHECK(kind IN ('IMPORT','EVENTS','PREVIEW','AUDIT')),
 facts jsonb NOT NULL CHECK(jsonb_typeof(facts)='array'), cutoff timestamptz NOT NULL,
 coverage_start timestamptz,
 CHECK(kind!='EVENTS' OR (coverage_start IS NOT NULL AND coverage_start < cutoff)),
 PRIMARY KEY(scope,kind,ref)
);
COMMENT ON TABLE business_batch IS '由授权投影账号装入的不可变受控输入';
COMMENT ON COLUMN business_batch.scope IS '组织范围';
COMMENT ON COLUMN business_batch.ref IS '批准的批次引用';
COMMENT ON COLUMN business_batch.kind IS '导入、事件、预览或外域脱敏审计';
COMMENT ON COLUMN business_batch.facts IS '按来源去重的有界行数组';
COMMENT ON COLUMN business_batch.coverage_start IS '事件完整覆盖的起点，缺少时不允许统计';
COMMENT ON COLUMN business_batch.cutoff IS '来源数据截止';

CREATE TABLE catalog_checkpoint (
 scope text NOT NULL REFERENCES business_deployment(scope), ref text NOT NULL, digest text NOT NULL, owner_id text NOT NULL,
 position integer NOT NULL, state text NOT NULL, PRIMARY KEY(scope,ref)
);
COMMENT ON TABLE catalog_checkpoint IS '白名单导入作业，每次提交一行与检查点';
COMMENT ON COLUMN catalog_checkpoint.scope IS '组织范围';
COMMENT ON COLUMN catalog_checkpoint.ref IS '批准输入引用';
COMMENT ON COLUMN catalog_checkpoint.digest IS '映射和输入摘要';
COMMENT ON COLUMN catalog_checkpoint.owner_id IS '发起主体';
COMMENT ON COLUMN catalog_checkpoint.position IS '已完成的行数';
COMMENT ON COLUMN catalog_checkpoint.state IS '暂停、完成或取消';
