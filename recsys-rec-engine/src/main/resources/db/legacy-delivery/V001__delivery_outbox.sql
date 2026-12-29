CREATE SCHEMA legacy_delivery_v1;
COMMENT ON SCHEMA legacy_delivery_v1 IS '隔离旧交付权威';
CREATE TABLE legacy_delivery_v1.binding (
    singleton boolean PRIMARY KEY DEFAULT true CHECK(singleton),
    scope text NOT NULL UNIQUE CHECK(scope ~ '^[A-Za-z0-9_-]{1,48}$'),
    source_id uuid NOT NULL,
    approval text NOT NULL CHECK(length(trim(approval)) BETWEEN 1 AND 120),
    active boolean NOT NULL DEFAULT false,
    UNIQUE(scope,source_id)
);
COMMENT ON TABLE legacy_delivery_v1.binding IS '单库交付来源登记，须以显式迁移激活';
COMMENT ON COLUMN legacy_delivery_v1.binding.singleton IS '本库独占受权来源';
COMMENT ON COLUMN legacy_delivery_v1.binding.scope IS '部署隔离范围';
COMMENT ON COLUMN legacy_delivery_v1.binding.source_id IS '下游行为库不可变来源号';
COMMENT ON COLUMN legacy_delivery_v1.binding.approval IS '迁移登记依据';
COMMENT ON COLUMN legacy_delivery_v1.binding.active IS '允许新签发，关闭后仍保留核对和补发能力';

CREATE TABLE legacy_delivery_v1.batch (
    scope text NOT NULL,
    source_id uuid NOT NULL,
    delivery_id uuid NOT NULL,
    event_id uuid NOT NULL,
    user_id bigint NOT NULL CHECK(user_id>0),
    bucket text,
    scene text,
    issued_ms bigint NOT NULL CHECK(issued_ms>0),
    digest text NOT NULL CHECK(digest ~ '^[a-f0-9]{64}$'),
    payload text NOT NULL CHECK(length(payload)<=1048576),
    PRIMARY KEY(scope,event_id),
    UNIQUE(scope,delivery_id),
    FOREIGN KEY(scope,source_id) REFERENCES legacy_delivery_v1.binding(scope,source_id)
);
COMMENT ON TABLE legacy_delivery_v1.batch IS '冻结兼容交付及其实际排序证据';
COMMENT ON COLUMN legacy_delivery_v1.batch.scope IS '部署隔离范围';
COMMENT ON COLUMN legacy_delivery_v1.batch.source_id IS '固定的下游行为库身份';
COMMENT ON COLUMN legacy_delivery_v1.batch.delivery_id IS '引擎独立签发的批次号';
COMMENT ON COLUMN legacy_delivery_v1.batch.event_id IS '批次交接逻辑消息号';
COMMENT ON COLUMN legacy_delivery_v1.batch.user_id IS '兼容用户号';
COMMENT ON COLUMN legacy_delivery_v1.batch.bucket IS '原服务端分桶';
COMMENT ON COLUMN legacy_delivery_v1.batch.scene IS '原交付场景';
COMMENT ON COLUMN legacy_delivery_v1.batch.issued_ms IS '引擎数据库交付时间毫秒';
COMMENT ON COLUMN legacy_delivery_v1.batch.digest IS '规范消息原文摘要';
COMMENT ON COLUMN legacy_delivery_v1.batch.payload IS '不可变发送原文';

CREATE TABLE legacy_delivery_v1.exposure (
    scope text NOT NULL,
    event_id uuid NOT NULL,
    exposure_id text NOT NULL CHECK(length(exposure_id)<=128 AND left(exposure_id,length(scope)+5)='ld1.'||scope||'.'),
    position int NOT NULL CHECK(position BETWEEN 1 AND 1000),
    item_id bigint NOT NULL CHECK(item_id>0),
    scored boolean NOT NULL,
    PRIMARY KEY(scope,exposure_id),
    UNIQUE(scope,event_id,position),
    FOREIGN KEY(scope,event_id) REFERENCES legacy_delivery_v1.batch(scope,event_id)
);
COMMENT ON TABLE legacy_delivery_v1.exposure IS '按物品回查未投影交付';
COMMENT ON COLUMN legacy_delivery_v1.exposure.scope IS '部署隔离范围';
COMMENT ON COLUMN legacy_delivery_v1.exposure.event_id IS '不可变批次事件';
COMMENT ON COLUMN legacy_delivery_v1.exposure.exposure_id IS '兼容曝光号，不能作为可见资格';
COMMENT ON COLUMN legacy_delivery_v1.exposure.position IS '一基交付位置';
COMMENT ON COLUMN legacy_delivery_v1.exposure.item_id IS '交付物品号';
COMMENT ON COLUMN legacy_delivery_v1.exposure.scored IS '本项是否具有本次实际排序证据';

CREATE TABLE legacy_delivery_v1.outbox (
    scope text NOT NULL,
    event_id uuid NOT NULL,
    state text NOT NULL DEFAULT 'READY' CHECK(state IN ('READY','SENDING','PUBLISHED','PAUSED')),
    attempts int NOT NULL DEFAULT 0 CHECK(attempts BETWEEN 0 AND 8),
    fence bigint NOT NULL DEFAULT 0 CHECK(fence>=0),
    due_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    reason text CHECK(reason IN ('LEASE','TRANSIENT','INVALID','RECOVERED')),
    published_at timestamptz,
    PRIMARY KEY(scope,event_id),
    FOREIGN KEY(scope,event_id) REFERENCES legacy_delivery_v1.batch(scope,event_id),
    CHECK((state='PUBLISHED')=(published_at IS NOT NULL))
);
COMMENT ON TABLE legacy_delivery_v1.outbox IS '旧曝光投递义务和租约，按原号重投';
COMMENT ON COLUMN legacy_delivery_v1.outbox.scope IS '部署隔离范围';
COMMENT ON COLUMN legacy_delivery_v1.outbox.event_id IS '原事件号';
COMMENT ON COLUMN legacy_delivery_v1.outbox.state IS '交接状态';
COMMENT ON COLUMN legacy_delivery_v1.outbox.attempts IS '上次人工恢复后已领取次数';
COMMENT ON COLUMN legacy_delivery_v1.outbox.fence IS '单调发送令牌';
COMMENT ON COLUMN legacy_delivery_v1.outbox.due_at IS '下次可领取时间或租约到期';
COMMENT ON COLUMN legacy_delivery_v1.outbox.reason IS '最后一次有界原因码';
COMMENT ON COLUMN legacy_delivery_v1.outbox.published_at IS '收件确认时间';

CREATE FUNCTION legacy_delivery_v1.immutable() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'immutable legacy delivery';
END $$;
CREATE TRIGGER immutable_batch BEFORE UPDATE OR DELETE ON legacy_delivery_v1.batch
    FOR EACH ROW EXECUTE FUNCTION legacy_delivery_v1.immutable();
CREATE TRIGGER immutable_exposure BEFORE UPDATE OR DELETE ON legacy_delivery_v1.exposure
    FOR EACH ROW EXECUTE FUNCTION legacy_delivery_v1.immutable();

CREATE INDEX delivery_due ON legacy_delivery_v1.outbox(scope,due_at,event_id)
    WHERE state IN ('READY','SENDING');
CREATE FUNCTION legacy_delivery_v1.protect_obligation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP='DELETE' OR OLD.state='PUBLISHED' OR (NEW.scope,NEW.event_id) IS DISTINCT FROM (OLD.scope,OLD.event_id)
       OR (NEW.state='SENDING' AND (OLD.state NOT IN ('READY','SENDING') OR OLD.due_at>clock_timestamp()
            OR NEW.fence<>OLD.fence+1 OR NEW.attempts<>OLD.attempts+1))
       OR (NEW.state<>'SENDING' AND NEW.fence<>OLD.fence)
       OR (NEW.state IN ('PUBLISHED','PAUSED') AND OLD.state<>'SENDING')
       OR (OLD.state='PAUSED' AND (NEW.state<>'READY' OR NEW.attempts<>0 OR NEW.reason IS DISTINCT FROM 'RECOVERED'))
       OR (NEW.state<>'SENDING' AND OLD.state<>'PAUSED' AND NEW.attempts<>OLD.attempts)
       OR (OLD.state='SENDING' AND NEW.state IN ('READY','PUBLISHED') AND OLD.due_at<=clock_timestamp()) THEN
        RAISE EXCEPTION 'invalid legacy obligation';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER protect_obligation BEFORE UPDATE OR DELETE ON legacy_delivery_v1.outbox
    FOR EACH ROW EXECUTE FUNCTION legacy_delivery_v1.protect_obligation();
