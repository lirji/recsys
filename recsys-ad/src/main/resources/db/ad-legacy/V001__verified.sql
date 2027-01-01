-- 仅在隔离 adDb 停止旧签发后安装。没有可信历史关联证明时保持空表。
CREATE SCHEMA ad_legacy_v1;
CREATE TABLE ad_legacy_v1.verified (
    request_id text NOT NULL CHECK(length(request_id) BETWEEN 1 AND 128),
    ad_id bigint NOT NULL CHECK(ad_id>0),
    impression_id bigint UNIQUE NOT NULL REFERENCES ad_event(id),
    advertiser_id bigint NOT NULL CHECK(advertiser_id>0),
    user_id bigint NOT NULL CHECK(user_id>0),
    position_no integer NOT NULL CHECK(position_no BETWEEN 1 AND 50),
    charge text NOT NULL CHECK(charge IN ('CPC','CPA','CPM')),
    cents bigint NOT NULL CHECK(cents>0),
    budget_day date NOT NULL,
    approval text NOT NULL CHECK(length(trim(approval))>0),
    PRIMARY KEY(request_id,ad_id)
);
COMMENT ON TABLE ad_legacy_v1.verified IS '隔离旧版已核对可见证据和报价的冻结归因，仅准受控导入';
COMMENT ON COLUMN ad_legacy_v1.verified.request_id IS '旧请求号';
COMMENT ON COLUMN ad_legacy_v1.verified.ad_id IS '原广告';
COMMENT ON COLUMN ad_legacy_v1.verified.impression_id IS '原曝光主键';
COMMENT ON COLUMN ad_legacy_v1.verified.advertiser_id IS '签发时广告主';
COMMENT ON COLUMN ad_legacy_v1.verified.user_id IS '签发时用户';
COMMENT ON COLUMN ad_legacy_v1.verified.position_no IS '最终可见槽位';
COMMENT ON COLUMN ad_legacy_v1.verified.charge IS '原计费类型';
COMMENT ON COLUMN ad_legacy_v1.verified.cents IS '核准旧报价分';
COMMENT ON COLUMN ad_legacy_v1.verified.budget_day IS '曝光时上海预算日';
COMMENT ON COLUMN ad_legacy_v1.verified.approval IS '可见性及旧账复核证据号';
CREATE INDEX verified_day ON ad_legacy_v1.verified(advertiser_id,budget_day);

CREATE TABLE ad_legacy_v1.accepted (
    request_id text NOT NULL,
    ad_id bigint NOT NULL,
    kind text NOT NULL CHECK(kind IN ('CLICK','CONVERSION')),
    event_id bigint NOT NULL UNIQUE REFERENCES ad_event(id),
    spent bigint NOT NULL CHECK(spent>=0),
    PRIMARY KEY(request_id,ad_id,kind),
    FOREIGN KEY(request_id,ad_id) REFERENCES ad_legacy_v1.verified
);
CREATE UNIQUE INDEX single_charge ON ad_legacy_v1.accepted(request_id,ad_id) WHERE spent>0;
COMMENT ON TABLE ad_legacy_v1.accepted IS '旧反馈受理凭据，仅用于派生隔离模拟投影，不生成资金流水';
COMMENT ON COLUMN ad_legacy_v1.accepted.request_id IS '原请求号';
COMMENT ON COLUMN ad_legacy_v1.accepted.ad_id IS '原广告';
COMMENT ON COLUMN ad_legacy_v1.accepted.kind IS '反馈类型';
COMMENT ON COLUMN ad_legacy_v1.accepted.event_id IS '唯一已提交反馈';
COMMENT ON COLUMN ad_legacy_v1.accepted.spent IS '该反馈贡献的模拟分，非结算反馈为零';

CREATE FUNCTION ad_legacy_v1.immutable() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'immutable verified legacy attribution';
END;
$$;
COMMENT ON FUNCTION ad_legacy_v1.immutable() IS '隔离旧归因及受理结果只追加，异议保留原证据';
CREATE TRIGGER protect_verified BEFORE UPDATE OR DELETE ON ad_legacy_v1.verified
    FOR EACH ROW EXECUTE FUNCTION ad_legacy_v1.immutable();
CREATE TRIGGER protect_accepted BEFORE UPDATE OR DELETE ON ad_legacy_v1.accepted
    FOR EACH ROW EXECUTE FUNCTION ad_legacy_v1.immutable();
