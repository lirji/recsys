CREATE SCHEMA legacy_inbox_v1;
COMMENT ON SCHEMA legacy_inbox_v1 IS '隔离旧交付接收';
CREATE TABLE legacy_inbox_v1.binding (
    singleton boolean PRIMARY KEY DEFAULT true CHECK(singleton),
    scope text NOT NULL UNIQUE CHECK(scope ~ '^[A-Za-z0-9_-]{1,48}$'),
    source_id uuid NOT NULL REFERENCES behavior_event_source(source_id),
    approval text NOT NULL CHECK(length(trim(approval)) BETWEEN 1 AND 120),
    active boolean NOT NULL DEFAULT false,
    UNIQUE(scope,source_id)
);
COMMENT ON TABLE legacy_inbox_v1.binding IS '单库交付来源登记，须以显式迁移激活';
COMMENT ON COLUMN legacy_inbox_v1.binding.singleton IS '本库独占受权来源';
COMMENT ON COLUMN legacy_inbox_v1.binding.scope IS '部署隔离范围';
COMMENT ON COLUMN legacy_inbox_v1.binding.source_id IS '下游行为库不可变来源号';
COMMENT ON COLUMN legacy_inbox_v1.binding.approval IS '迁移登记依据';
COMMENT ON COLUMN legacy_inbox_v1.binding.active IS '独占兼容曝光写入';

CREATE TABLE legacy_inbox_v1.batch (
    scope text NOT NULL,
    source_id uuid NOT NULL,
    delivery_id uuid NOT NULL,
    event_id uuid NOT NULL,
    user_id bigint NOT NULL CHECK(user_id>0),
    bucket text,
    scene text,
    issued_ms bigint NOT NULL CHECK(issued_ms>0),
    digest text NOT NULL CHECK(digest ~ '^[a-f0-9]{64}$'),
    accepted_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY(scope,event_id),
    UNIQUE(scope,delivery_id),
    FOREIGN KEY(scope,source_id) REFERENCES legacy_inbox_v1.binding(scope,source_id)
);
COMMENT ON TABLE legacy_inbox_v1.batch IS '兼容交付接收登记，重复消息与原摘要核对';
COMMENT ON COLUMN legacy_inbox_v1.batch.scope IS '部署隔离范围';
COMMENT ON COLUMN legacy_inbox_v1.batch.source_id IS '固定的下游行为库身份';
COMMENT ON COLUMN legacy_inbox_v1.batch.delivery_id IS '引擎独立签发的批次号';
COMMENT ON COLUMN legacy_inbox_v1.batch.event_id IS '批次交接逻辑消息号';
COMMENT ON COLUMN legacy_inbox_v1.batch.user_id IS '兼容用户号';
COMMENT ON COLUMN legacy_inbox_v1.batch.bucket IS '原服务端分桶';
COMMENT ON COLUMN legacy_inbox_v1.batch.scene IS '原交付场景';
COMMENT ON COLUMN legacy_inbox_v1.batch.issued_ms IS '引擎数据库交付时间毫秒';
COMMENT ON COLUMN legacy_inbox_v1.batch.digest IS '规范消息原文摘要';
COMMENT ON COLUMN legacy_inbox_v1.batch.accepted_at IS '行为投影落库时间';

CREATE TABLE legacy_inbox_v1.exposure (
    scope text NOT NULL,
    event_id uuid NOT NULL,
    exposure_id text NOT NULL CHECK(length(exposure_id)<=128 AND left(exposure_id,length(scope)+5)='ld1.'||scope||'.'),
    position int NOT NULL CHECK(position BETWEEN 1 AND 1000),
    item_id bigint NOT NULL CHECK(item_id>0),
    scored boolean NOT NULL,
    PRIMARY KEY(scope,exposure_id),
    UNIQUE(scope,event_id,position),
    FOREIGN KEY(scope,event_id) REFERENCES legacy_inbox_v1.batch(scope,event_id)
);
COMMENT ON TABLE legacy_inbox_v1.exposure IS '接收端兼容曝光去重及归因';
COMMENT ON COLUMN legacy_inbox_v1.exposure.scope IS '部署隔离范围';
COMMENT ON COLUMN legacy_inbox_v1.exposure.event_id IS '不可变批次事件';
COMMENT ON COLUMN legacy_inbox_v1.exposure.exposure_id IS '兼容曝光号，不能作为可见资格';
COMMENT ON COLUMN legacy_inbox_v1.exposure.position IS '一基交付位置';
COMMENT ON COLUMN legacy_inbox_v1.exposure.item_id IS '交付物品号';
COMMENT ON COLUMN legacy_inbox_v1.exposure.scored IS '本项是否具有本次实际排序证据';

CREATE FUNCTION legacy_inbox_v1.immutable() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'immutable legacy delivery';
END $$;
CREATE TRIGGER immutable_batch BEFORE UPDATE OR DELETE ON legacy_inbox_v1.batch
    FOR EACH ROW EXECUTE FUNCTION legacy_inbox_v1.immutable();
CREATE TRIGGER immutable_exposure BEFORE UPDATE OR DELETE ON legacy_inbox_v1.exposure
    FOR EACH ROW EXECUTE FUNCTION legacy_inbox_v1.immutable();

-- 同一已迁移行为源禁止旧异步写和收件投影并存。此约束与用户点击的唯一约束互相独立。
CREATE UNIQUE INDEX legacy_delivery_impression ON user_behavior(exposure_id)
    WHERE action='IMPRESSION' AND left(exposure_id,4)='ld1.';
CREATE FUNCTION legacy_inbox_v1.protect_impression() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.action='IMPRESSION' AND (left(NEW.exposure_id,4)='ld1.' OR
            EXISTS(SELECT 1 FROM legacy_inbox_v1.binding WHERE active))
       AND NOT EXISTS(SELECT 1 FROM legacy_inbox_v1.exposure e JOIN legacy_inbox_v1.batch b USING(scope,event_id)
            WHERE e.exposure_id=NEW.exposure_id AND b.user_id=NEW.user_id AND e.item_id=NEW.item_id
              AND e.position=NEW.position AND b.bucket IS NOT DISTINCT FROM NEW.bucket AND b.scene IS NOT DISTINCT FROM NEW.scene)
    THEN RAISE EXCEPTION 'legacy impression requires committed inbox'; END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER legacy_impression_source BEFORE INSERT ON user_behavior
    FOR EACH ROW EXECUTE FUNCTION legacy_inbox_v1.protect_impression();
