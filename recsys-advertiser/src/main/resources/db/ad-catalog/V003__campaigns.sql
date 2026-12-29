-- 只能用原可靠目录的物理安装器逐片追加，不变更原目录和业务表。
DO $$ BEGIN
 IF NOT EXISTS(SELECT 1 FROM advertiser_catalog_schema_history
   WHERE shard_id=current_setting('recsys.catalog.install_shard')::smallint AND version=2)
   OR length(coalesce(current_setting('recsys.catalog.install_sha256',true),''))<>64 THEN
   RAISE EXCEPTION 'CATALOG_V002_REQUIRED';
 END IF;
END $$;

CREATE TABLE public.campaign_plan (
    scope_code text NOT NULL,
    advertiser_id bigint NOT NULL CHECK(advertiser_id>0),
    campaign_id bigint NOT NULL CHECK(campaign_id>0),
    state text NOT NULL CHECK(state IN ('DRAFT','ACTIVE','PAUSED','ARCHIVED')),
    revision bigint NOT NULL CHECK(revision>0),
    spec_bytes bytea NOT NULL,
    PRIMARY KEY(scope_code,advertiser_id,campaign_id)
);
COMMENT ON TABLE public.campaign_plan IS '广告主同片推广计划';
COMMENT ON COLUMN public.campaign_plan.scope_code IS '隔离环境和目录源';
COMMENT ON COLUMN public.campaign_plan.advertiser_id IS '所属广告主与分库键';
COMMENT ON COLUMN public.campaign_plan.campaign_id IS '稳定计划编号';
COMMENT ON COLUMN public.campaign_plan.state IS '计划自身状态';
COMMENT ON COLUMN public.campaign_plan.revision IS '乐观版本';
COMMENT ON COLUMN public.campaign_plan.spec_bytes IS '含名称、目标、有效期、时区和日上限的不可变版本内容';

CREATE TABLE public.campaign_group (
    scope_code text NOT NULL,
    advertiser_id bigint NOT NULL CHECK(advertiser_id>0),
    campaign_id bigint NOT NULL,
    group_id bigint NOT NULL CHECK(group_id>0),
    state text NOT NULL CHECK(state IN ('DRAFT','ACTIVE','PAUSED','ARCHIVED')),
    revision bigint NOT NULL CHECK(revision>0),
    spec_bytes bytea NOT NULL,
    PRIMARY KEY(scope_code,advertiser_id,group_id),
    FOREIGN KEY(scope_code,advertiser_id,campaign_id) REFERENCES campaign_plan
);
COMMENT ON TABLE public.campaign_group IS '计划下广告组';
COMMENT ON COLUMN public.campaign_group.scope_code IS '隔离环境和目录源';
COMMENT ON COLUMN public.campaign_group.advertiser_id IS '所属广告主与分库键';
COMMENT ON COLUMN public.campaign_group.campaign_id IS '所属计划';
COMMENT ON COLUMN public.campaign_group.group_id IS '同广告主唯一组编号';
COMMENT ON COLUMN public.campaign_group.state IS '组自身状态';
COMMENT ON COLUMN public.campaign_group.revision IS '乐观版本';
COMMENT ON COLUMN public.campaign_group.spec_bytes IS '名称、受众、模式、时段及可选日额度';

CREATE TABLE public.campaign_ad (
    scope_code text NOT NULL,
    advertiser_id bigint NOT NULL CHECK(advertiser_id>0),
    group_id bigint NOT NULL,
    ad_id bigint NOT NULL CHECK(ad_id>0),
    ad_version bigint NOT NULL CHECK(ad_version>0),
    revision bigint NOT NULL CHECK(revision>0),
    spec_bytes bytea NOT NULL,
    PRIMARY KEY(scope_code,advertiser_id,ad_id),
    UNIQUE(scope_code,ad_id),
    FOREIGN KEY(scope_code,advertiser_id,group_id) REFERENCES campaign_group
);
COMMENT ON TABLE public.campaign_ad IS '广告唯一当前归属，原版本随命令保留';
COMMENT ON COLUMN public.campaign_ad.scope_code IS '隔离环境和目录源';
COMMENT ON COLUMN public.campaign_ad.advertiser_id IS '所属广告主与分库键';
COMMENT ON COLUMN public.campaign_ad.group_id IS '归属组';
COMMENT ON COLUMN public.campaign_ad.ad_id IS '广告编号';
COMMENT ON COLUMN public.campaign_ad.ad_version IS '此次绑定的权威目录版本';
COMMENT ON COLUMN public.campaign_ad.revision IS '归属版本';
COMMENT ON COLUMN public.campaign_ad.spec_bytes IS '含关联物品与广告版本的绑定配置';

CREATE TABLE public.campaign_receipt (
    scope_code text NOT NULL,
    advertiser_id bigint NOT NULL CHECK(advertiser_id>0),
    command_id text NOT NULL,
    shard_id integer NOT NULL CHECK(shard_id=advertiser_id%2),
    actor_sha text NOT NULL,
    intent_sha text NOT NULL,
    generation bigint NOT NULL CHECK(generation>0),
    object_kind text NOT NULL,
    object_id bigint NOT NULL CHECK(object_id>0),
    revision bigint NOT NULL CHECK(revision>0),
    snapshot_sha text NOT NULL,
    snapshot_bytes bytea NOT NULL,
    phase text NOT NULL CHECK(phase IN ('PENDING','EFFECTIVE')),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    updated_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY(scope_code,advertiser_id,command_id),
    UNIQUE(scope_code,advertiser_id,generation)
);
COMMENT ON TABLE public.campaign_receipt IS '计划命令、不可变全量版本与待发布回执';
COMMENT ON COLUMN public.campaign_receipt.scope_code IS '隔离环境和目录源';
COMMENT ON COLUMN public.campaign_receipt.advertiser_id IS '所属广告主与分库键';
COMMENT ON COLUMN public.campaign_receipt.command_id IS '原始命令编号';
COMMENT ON COLUMN public.campaign_receipt.shard_id IS '物理所有者';
COMMENT ON COLUMN public.campaign_receipt.actor_sha IS '操作主体摘要';
COMMENT ON COLUMN public.campaign_receipt.intent_sha IS '包含源、条件及请求的摘要';
COMMENT ON COLUMN public.campaign_receipt.generation IS '广告主单调全量版本';
COMMENT ON COLUMN public.campaign_receipt.object_kind IS '资源类型';
COMMENT ON COLUMN public.campaign_receipt.object_id IS '资源编号';
COMMENT ON COLUMN public.campaign_receipt.revision IS '命令完成的资源版本';
COMMENT ON COLUMN public.campaign_receipt.snapshot_sha IS '待发布的原始字节摘要';
COMMENT ON COLUMN public.campaign_receipt.snapshot_bytes IS '完整签发约束快照';
COMMENT ON COLUMN public.campaign_receipt.phase IS '投放端确认状态';
COMMENT ON COLUMN public.campaign_receipt.created_at IS '持久受理时间';
COMMENT ON COLUMN public.campaign_receipt.updated_at IS '最新确认或重试时间';

CREATE INDEX campaign_state_page ON campaign_plan(scope_code,advertiser_id,state,campaign_id);
CREATE INDEX group_parent_page ON campaign_group(scope_code,advertiser_id,campaign_id,state,group_id);
CREATE INDEX ad_parent_page ON campaign_ad(scope_code,advertiser_id,group_id,ad_id);
CREATE UNIQUE INDEX campaign_one_pending ON campaign_receipt(scope_code,advertiser_id) WHERE phase='PENDING';
CREATE INDEX campaign_backlog ON campaign_receipt(scope_code,updated_at,advertiser_id) WHERE phase='PENDING';

CREATE FUNCTION preserve_campaign_receipt() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF TG_OP='UPDATE' AND OLD.phase='PENDING' AND
    (to_jsonb(OLD)-'phase'-'updated_at')=(to_jsonb(NEW)-'phase'-'updated_at') THEN RETURN NEW; END IF;
 RAISE EXCEPTION 'CAMPAIGN_IMMUTABLE';
END $$;
COMMENT ON FUNCTION preserve_campaign_receipt() IS '已归档快照与回执不可重写，待确认只能更新阶段和触达时间';
CREATE TRIGGER campaign_immutable BEFORE UPDATE OR DELETE ON campaign_receipt
 FOR EACH ROW EXECUTE FUNCTION preserve_campaign_receipt();
INSERT INTO advertiser_catalog_schema_history(shard_id,version,description,script_sha256)
 VALUES(current_setting('recsys.catalog.install_shard')::smallint,3,'计划广告组与同片待发布快照',current_setting('recsys.catalog.install_sha256'));
