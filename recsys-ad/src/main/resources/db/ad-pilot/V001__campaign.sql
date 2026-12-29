CREATE SCHEMA ad_pilot_v1;
COMMENT ON SCHEMA ad_pilot_v1 IS '单一计费所有者的受控广告试点，与历史曝光和沙箱全分离';
CREATE TABLE ad_pilot_v1.campaign_book (
    scope text NOT NULL,
    advertiser_id bigint NOT NULL,
    generation bigint NOT NULL CHECK(generation>0),
    source_id text NOT NULL,
    command_id text NOT NULL,
    digest text NOT NULL,
    payload bytea NOT NULL CHECK(octet_length(payload) BETWEEN 1 AND 524288),
    applied_ms bigint NOT NULL,
    PRIMARY KEY(scope,advertiser_id,generation),
    UNIQUE(scope,advertiser_id,command_id),
    FOREIGN KEY(scope,advertiser_id) REFERENCES finance_v1.account
);
COMMENT ON TABLE ad_pilot_v1.campaign_book IS '投放端确认的计划全量版本';
COMMENT ON COLUMN ad_pilot_v1.campaign_book.scope IS '隔离范围';
COMMENT ON COLUMN ad_pilot_v1.campaign_book.advertiser_id IS '广告主';
COMMENT ON COLUMN ad_pilot_v1.campaign_book.generation IS '单调版本';
COMMENT ON COLUMN ad_pilot_v1.campaign_book.source_id IS '目录源';
COMMENT ON COLUMN ad_pilot_v1.campaign_book.command_id IS '目录命令号';
COMMENT ON COLUMN ad_pilot_v1.campaign_book.digest IS '规范原文字节摘要';
COMMENT ON COLUMN ad_pilot_v1.campaign_book.payload IS '父子、绑定和金额上限';
COMMENT ON COLUMN ad_pilot_v1.campaign_book.applied_ms IS '投放端持久确认时间';

CREATE TABLE ad_pilot_v1.budget (
    scope text NOT NULL,
    advertiser_id bigint NOT NULL,
    day_id integer NOT NULL,
    tier integer NOT NULL CHECK(tier BETWEEN 0 AND 2),
    resource_id bigint NOT NULL CHECK(resource_id>0),
    held bigint NOT NULL DEFAULT 0 CHECK(held>=0),
    charged bigint NOT NULL DEFAULT 0 CHECK(charged>=0),
    limit_micros bigint NOT NULL CHECK(limit_micros>0),
    generation bigint NOT NULL,
    PRIMARY KEY(scope,advertiser_id,day_id,tier,resource_id),
    FOREIGN KEY(scope,advertiser_id,generation) REFERENCES ad_pilot_v1.campaign_book,
    CHECK(held+charged<=limit_micros)
);
COMMENT ON TABLE ad_pilot_v1.budget IS '各层级按预占日计数，父级和子级金额同事务变化';
COMMENT ON COLUMN ad_pilot_v1.budget.scope IS '隔离范围';
COMMENT ON COLUMN ad_pilot_v1.budget.advertiser_id IS '广告主';
COMMENT ON COLUMN ad_pilot_v1.budget.day_id IS '预占上海自然日';
COMMENT ON COLUMN ad_pilot_v1.budget.tier IS '账户、计划、组固定锁顺序';
COMMENT ON COLUMN ad_pilot_v1.budget.resource_id IS '对应层级编号';
COMMENT ON COLUMN ad_pilot_v1.budget.held IS '冻结微元';
COMMENT ON COLUMN ad_pilot_v1.budget.charged IS '已结微元';
COMMENT ON COLUMN ad_pilot_v1.budget.limit_micros IS '最近成功预占时使用的限额';
COMMENT ON COLUMN ad_pilot_v1.budget.generation IS '最近成功预占的配置版本';

CREATE TRIGGER immutable_book BEFORE UPDATE OR DELETE ON ad_pilot_v1.campaign_book
FOR EACH ROW EXECUTE FUNCTION finance_v1.guard();
