-- 来源方拥有独立修订流。执行器只读投影，不授予修改来源或直接变更旧特征的权限。
CREATE SCHEMA feature_source_v1;
COMMENT ON SCHEMA feature_source_v1 IS '来源方交付的评分修订，使用范围内的隔离实体编号';
CREATE TABLE feature_source_v1.revision (
    scope text NOT NULL CHECK (scope ~ '^[a-zA-Z0-9_-]{1,48}$'),
    source_revision bigint NOT NULL CHECK (source_revision > 0),
    entity text NOT NULL CHECK (entity IN ('USER','ITEM','RATING')),
    entity_ref bigint NOT NULL CHECK (entity_ref > 0),
    event_ms bigint NOT NULL CHECK (event_ms BETWEEN 0 AND 253402300799999),
    available_ms bigint NOT NULL CHECK (available_ms BETWEEN event_ms AND 253402300799999),
    dataset_id text,
    half_stars integer,
    PRIMARY KEY(scope,source_revision),
    CHECK ((entity IN ('USER','ITEM') AND dataset_id IS NULL AND half_stars IS NULL)
        OR (entity='RATING' AND entity_ref <= 1000000 AND dataset_id IS NOT NULL
            AND dataset_id ~ '^[a-f0-9]{64}$' AND half_stars IS NOT NULL AND half_stars BETWEEN 1 AND 10))
);
COMMENT ON TABLE feature_source_v1.revision IS '按范围从一开始连续编号的只追加删除与评分订正记录';
COMMENT ON COLUMN feature_source_v1.revision.scope IS '与特征计划一致的授权范围';
COMMENT ON COLUMN feature_source_v1.revision.source_revision IS '来源修订序号，水位包含此序号';
COMMENT ON COLUMN feature_source_v1.revision.entity IS 'USER 或 ITEM 为删除，RATING 为指定批次的评分订正';
COMMENT ON COLUMN feature_source_v1.revision.entity_ref IS '范围内用户号、物品号或批次内原始评分行号';
COMMENT ON COLUMN feature_source_v1.revision.event_ms IS '包含边界的删除上界或原评分事件时刻，毫秒';
COMMENT ON COLUMN feature_source_v1.revision.available_ms IS '修订可用时刻，毫秒，不早于事件时刻';
COMMENT ON COLUMN feature_source_v1.revision.dataset_id IS '仅评分订正必填的原始批次摘要';
COMMENT ON COLUMN feature_source_v1.revision.half_stars IS '仅评分订正必填的新评分，单位为半星';

CREATE FUNCTION feature_source_v1.immutable_revision() RETURNS trigger LANGUAGE plpgsql AS
'BEGIN RAISE EXCEPTION ''immutable feature revision''; END;';
CREATE TRIGGER immutable_revision BEFORE UPDATE OR DELETE OR TRUNCATE ON feature_source_v1.revision
    FOR EACH STATEMENT EXECUTE FUNCTION feature_source_v1.immutable_revision();

CREATE VIEW jobs_api_v1.feature_revisions AS
SELECT scope,source_revision,entity,entity_ref,event_ms,available_ms,dataset_id,half_stars
FROM feature_source_v1.revision;
COMMENT ON VIEW jobs_api_v1.feature_revisions IS '仅供受限回填执行器分页核对，不向线上应用开放';

-- 正整数主键唯一，只有计数与最大值同时等于授权水位才没有空洞或未处理的新修订。
CREATE VIEW jobs_api_v1.feature_source_ready AS
SELECT h.scope,h.plan_id,h.delete_watermark
FROM jobs_v1.feature_source_head h
CROSS JOIN LATERAL (
    SELECT count(*) AS n,coalesce(max(source_revision),0) AS latest
    FROM feature_source_v1.revision r WHERE r.scope=h.scope
) revisions
WHERE h.delete_watermark=revisions.n AND h.delete_watermark=revisions.latest;
COMMENT ON VIEW jobs_api_v1.feature_source_ready IS '已覆盖最新删除与订正且无缺号的来源授权，空流仅接受显式零水位';
