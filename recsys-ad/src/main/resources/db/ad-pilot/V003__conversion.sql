CREATE TABLE ad_pilot_v1.partner (
    scope text NOT NULL,
    source text NOT NULL,
    organization text NOT NULL,
    advertiser_id bigint NOT NULL CHECK(advertiser_id>0),
    certificate_sha text NOT NULL CHECK(certificate_sha ~ '^[a-f0-9]{64}$'),
    objective text NOT NULL CHECK(objective='PURCHASE'),
    approval text NOT NULL CHECK(length(approval)>0),
    accepting boolean NOT NULL DEFAULT false,
    reading boolean NOT NULL DEFAULT false,
    independent boolean NOT NULL DEFAULT false,
    PRIMARY KEY(scope,source),
    UNIQUE(scope,certificate_sha),
    UNIQUE(scope,source,advertiser_id)
);
COMMENT ON TABLE ad_pilot_v1.partner IS '证书、组织、来源与广告主的固定接入关系';
COMMENT ON COLUMN ad_pilot_v1.partner.scope IS '隔离范围';
COMMENT ON COLUMN ad_pilot_v1.partner.source IS '分配的来源别名';
COMMENT ON COLUMN ad_pilot_v1.partner.organization IS '获准组织';
COMMENT ON COLUMN ad_pilot_v1.partner.advertiser_id IS '固定广告主';
COMMENT ON COLUMN ad_pilot_v1.partner.certificate_sha IS '服务端验证的客户端证书摘要';
COMMENT ON COLUMN ad_pilot_v1.partner.objective IS '核准目标';
COMMENT ON COLUMN ad_pilot_v1.partner.approval IS '数据使用范围依据';
COMMENT ON COLUMN ad_pilot_v1.partner.accepting IS '新事件接收';
COMMENT ON COLUMN ad_pilot_v1.partner.reading IS '原号查询';
COMMENT ON COLUMN ad_pilot_v1.partner.independent IS '受权提供独立随机试验结果';

CREATE TABLE ad_pilot_v1.effect (
    scope text NOT NULL,
    effect_id text NOT NULL,
    audit_id text NOT NULL,
    advertiser_id bigint NOT NULL,
    source text NOT NULL,
    main_event text NOT NULL,
    business_key text NOT NULL,
    intent text NOT NULL,
    subject text NOT NULL,
    objective text NOT NULL,
    delivery_ref text,
    original_id text,
    adjustment text CHECK(adjustment IN ('REPRICE','CANCEL','RETURN')),
    amount bigint NOT NULL CHECK(amount>=0),
    occurred_ms bigint NOT NULL,
    received_ms bigint NOT NULL,
    attribution text NOT NULL CHECK(attribution IN ('PENDING','NO_TOUCH','MATCHED','LATE','INVALID','ADJUSTED')),
    settlement text NOT NULL CHECK(settlement IN ('NONE','WAITING','CHARGED','ALREADY_CHARGED','REVIEW')),
    reason text NOT NULL,
    attempts integer NOT NULL CHECK(attempts BETWEEN 0 AND 64),
    next_ms bigint,
    PRIMARY KEY(scope,effect_id),
    UNIQUE(scope,audit_id),
    FOREIGN KEY(scope,source,advertiser_id) REFERENCES ad_pilot_v1.partner(scope,source,advertiser_id),
    CHECK((original_id IS NULL)=(adjustment IS NULL)),
    CHECK((attribution='PENDING')=(next_ms IS NOT NULL)),
    CHECK((attribution='PENDING')=(settlement='WAITING'))
);
COMMENT ON TABLE ad_pilot_v1.effect IS '广告主订单级或明细级业务效果及追加调整';
COMMENT ON COLUMN ad_pilot_v1.effect.scope IS '隔离范围';
COMMENT ON COLUMN ad_pilot_v1.effect.effect_id IS '跨来源业务去重摘要';
COMMENT ON COLUMN ad_pilot_v1.effect.audit_id IS '管理界面脱敏游标';
COMMENT ON COLUMN ad_pilot_v1.effect.advertiser_id IS '归属广告主';
COMMENT ON COLUMN ad_pilot_v1.effect.source IS '原受理来源';
COMMENT ON COLUMN ad_pilot_v1.effect.main_event IS '最先受理的来源事件号';
COMMENT ON COLUMN ad_pilot_v1.effect.business_key IS '订单、明细、广告主和目标的联合摘要';
COMMENT ON COLUMN ad_pilot_v1.effect.intent IS '规范化业务事实摘要';
COMMENT ON COLUMN ad_pilot_v1.effect.subject IS '已去标识主体';
COMMENT ON COLUMN ad_pilot_v1.effect.objective IS '获准目标';
COMMENT ON COLUMN ad_pilot_v1.effect.delivery_ref IS '可选原始资格';
COMMENT ON COLUMN ad_pilot_v1.effect.original_id IS '同来源被调整的原事件号';
COMMENT ON COLUMN ad_pilot_v1.effect.adjustment IS '追加事实类型';
COMMENT ON COLUMN ad_pilot_v1.effect.amount IS '结果价值微元，与广告报价无关';
COMMENT ON COLUMN ad_pilot_v1.effect.occurred_ms IS '业务发生时间';
COMMENT ON COLUMN ad_pilot_v1.effect.received_ms IS '投放库受理时间';
COMMENT ON COLUMN ad_pilot_v1.effect.attribution IS '原触点归因状态';
COMMENT ON COLUMN ad_pilot_v1.effect.settlement IS '资格入账状态';
COMMENT ON COLUMN ad_pilot_v1.effect.reason IS '结果原因码';
COMMENT ON COLUMN ad_pilot_v1.effect.attempts IS '已尝试关联次数';
COMMENT ON COLUMN ad_pilot_v1.effect.next_ms IS '待关联下次推进';

CREATE TABLE ad_pilot_v1.conversion_inbox (
    scope text NOT NULL,
    source text NOT NULL,
    event_id text NOT NULL,
    effect_id text NOT NULL,
    intent text NOT NULL,
    duplicate boolean NOT NULL,
    received_ms bigint NOT NULL,
    PRIMARY KEY(scope,source,event_id),
    FOREIGN KEY(scope,source) REFERENCES ad_pilot_v1.partner,
    FOREIGN KEY(scope,effect_id) REFERENCES ad_pilot_v1.effect
);
COMMENT ON TABLE ad_pilot_v1.conversion_inbox IS '来源事件原号与业务效果关联，同单多号仅保留一个事实';
COMMENT ON COLUMN ad_pilot_v1.conversion_inbox.scope IS '隔离范围';
COMMENT ON COLUMN ad_pilot_v1.conversion_inbox.source IS '经验证的来源';
COMMENT ON COLUMN ad_pilot_v1.conversion_inbox.event_id IS '不可复用的事件号';
COMMENT ON COLUMN ad_pilot_v1.conversion_inbox.effect_id IS '归一后的业务效果';
COMMENT ON COLUMN ad_pilot_v1.conversion_inbox.intent IS '语义摘要';
COMMENT ON COLUMN ad_pilot_v1.conversion_inbox.duplicate IS '是否异号同业务事实';
COMMENT ON COLUMN ad_pilot_v1.conversion_inbox.received_ms IS '接收时刻';

CREATE INDEX effect_retry ON ad_pilot_v1.effect(scope,next_ms,effect_id) WHERE attribution='PENDING';
CREATE INDEX effect_page ON ad_pilot_v1.effect(scope,advertiser_id,audit_id);
CREATE UNIQUE INDEX one_conversion_charge ON ad_pilot_v1.effect(scope,delivery_ref) WHERE settlement='CHARGED';
CREATE UNIQUE INDEX one_order_effect ON ad_pilot_v1.effect(scope,advertiser_id,business_key) WHERE original_id IS NULL;
CREATE TRIGGER immutable_inbox BEFORE UPDATE OR DELETE ON ad_pilot_v1.conversion_inbox
FOR EACH ROW EXECUTE FUNCTION finance_v1.guard();

CREATE FUNCTION ad_pilot_v1.keep_effect() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF TG_OP='UPDATE' AND OLD.attribution='PENDING' AND NEW.attempts=OLD.attempts+1
    AND (to_jsonb(OLD)-'attribution'-'settlement'-'reason'-'attempts'-'next_ms')=
        (to_jsonb(NEW)-'attribution'-'settlement'-'reason'-'attempts'-'next_ms') THEN RETURN NEW; END IF;
 RAISE EXCEPTION 'IMMUTABLE_CONVERSION';
END;
$$;
COMMENT ON FUNCTION ad_pilot_v1.keep_effect() IS '业务事实固定，仅待关联事件可有界推进，修改价值必须追加调整';
CREATE TRIGGER preserve_effect BEFORE UPDATE OR DELETE ON ad_pilot_v1.effect
FOR EACH ROW EXECUTE FUNCTION ad_pilot_v1.keep_effect();
