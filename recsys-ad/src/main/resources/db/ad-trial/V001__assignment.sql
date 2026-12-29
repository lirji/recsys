CREATE SCHEMA ad_trial_v1;
COMMENT ON SCHEMA ad_trial_v1 IS '独立结果随机化隔离验证，不读取历史末位采样';
CREATE TABLE ad_trial_v1.policy (
    scope text NOT NULL,
    trial text NOT NULL,
    source text NOT NULL,
    advertiser_id bigint NOT NULL CHECK(advertiser_id>0),
    objective text NOT NULL,
    outcome_source text NOT NULL CHECK(outcome_source<>source),
    approval text NOT NULL CHECK(length(approval)>0),
    traffic text NOT NULL CHECK(traffic='ISOLATED'),
    salt text NOT NULL CHECK(salt ~ '^[a-f0-9]{64}$'),
    model_sha text NOT NULL CHECK(model_sha ~ '^[a-f0-9]{64}$'),
    start_ms bigint NOT NULL CHECK(start_ms>0),
    end_ms bigint NOT NULL CHECK(end_ms>start_ms),
    horizon_ms bigint NOT NULL CHECK(horizon_ms BETWEEN 1000 AND 31536000000),
    treatment_bps integer NOT NULL CHECK(treatment_bps BETWEEN 500 AND 9500),
    validation_bps integer NOT NULL CHECK(validation_bps BETWEEN 500 AND 9500),
    tolerance_bps integer NOT NULL CHECK(tolerance_bps BETWEEN 0 AND 5000),
    minimum_arm integer NOT NULL CHECK(minimum_arm>=2),
    admission boolean NOT NULL DEFAULT false,
    observation boolean NOT NULL DEFAULT false,
    review boolean NOT NULL DEFAULT false,
    PRIMARY KEY(scope,trial),
    UNIQUE(scope,trial,source,advertiser_id)
);
COMMENT ON TABLE ad_trial_v1.policy IS '授权的试验范围、固定分流与独立结果来源';
COMMENT ON COLUMN ad_trial_v1.policy.scope IS '隔离范围';
COMMENT ON COLUMN ad_trial_v1.policy.trial IS '一次登记的试验版本';
COMMENT ON COLUMN ad_trial_v1.policy.source IS '获准的展示来源';
COMMENT ON COLUMN ad_trial_v1.policy.advertiser_id IS '固定广告主';
COMMENT ON COLUMN ad_trial_v1.policy.objective IS '冻结的独立结果定义';
COMMENT ON COLUMN ad_trial_v1.policy.outcome_source IS '单独授权的业务结果来源';
COMMENT ON COLUMN ad_trial_v1.policy.approval IS '事前审批引用';
COMMENT ON COLUMN ad_trial_v1.policy.traffic IS '只允许隔离演练';
COMMENT ON COLUMN ad_trial_v1.policy.salt IS '事前确定的分流盐';
COMMENT ON COLUMN ad_trial_v1.policy.model_sha IS '冻结的分段模型';
COMMENT ON COLUMN ad_trial_v1.policy.start_ms IS '入组起点';
COMMENT ON COLUMN ad_trial_v1.policy.end_ms IS '停止新增的时点';
COMMENT ON COLUMN ad_trial_v1.policy.horizon_ms IS '固定用户结果成熟窗';
COMMENT ON COLUMN ad_trial_v1.policy.treatment_bps IS '投放组事前概率万分比';
COMMENT ON COLUMN ad_trial_v1.policy.validation_bps IS '与分组独立的验证用户比例';
COMMENT ON COLUMN ad_trial_v1.policy.tolerance_bps IS '样本比例允许的最大绝对偏差';
COMMENT ON COLUMN ad_trial_v1.policy.minimum_arm IS '验证集每臂最少用户数';
COMMENT ON COLUMN ad_trial_v1.policy.admission IS '是否继续受理机会';
COMMENT ON COLUMN ad_trial_v1.policy.observation IS '是否继续受理独立结果';
COMMENT ON COLUMN ad_trial_v1.policy.review IS '是否允许汇总复核';

CREATE TABLE ad_trial_v1.participant (
    scope text NOT NULL,
    trial text NOT NULL,
    subject text NOT NULL CHECK(subject ~ '^[a-f0-9]{64}$'),
    treatment boolean NOT NULL,
    validation boolean NOT NULL,
    first_ms bigint NOT NULL,
    mature_ms bigint NOT NULL CHECK(mature_ms>first_ms),
    score_ppm integer NOT NULL CHECK(score_ppm BETWEEN -1000000 AND 1000000),
    PRIMARY KEY(scope,trial,subject),
    UNIQUE(scope,trial,subject,treatment),
    FOREIGN KEY(scope,trial) REFERENCES ad_trial_v1.policy(scope,trial)
);
COMMENT ON TABLE ad_trial_v1.participant IS '按用户固定的首次机会、潜在结果分数及试验分组';
COMMENT ON COLUMN ad_trial_v1.participant.scope IS '隔离范围';
COMMENT ON COLUMN ad_trial_v1.participant.trial IS '试验版本';
COMMENT ON COLUMN ad_trial_v1.participant.subject IS '受权主体引用';
COMMENT ON COLUMN ad_trial_v1.participant.treatment IS '投放臂，假为留空对照';
COMMENT ON COLUMN ad_trial_v1.participant.validation IS '验证集标记，固定在用户级';
COMMENT ON COLUMN ad_trial_v1.participant.first_ms IS '首次入组的服务器时间';
COMMENT ON COLUMN ad_trial_v1.participant.mature_ms IS '完整观察窗截止';
COMMENT ON COLUMN ad_trial_v1.participant.score_ppm IS '首次分配前的预测增量百万分数';

CREATE TABLE ad_trial_v1.opportunity (
    scope text NOT NULL,
    operation_id text NOT NULL,
    trial text NOT NULL,
    source text NOT NULL,
    advertiser_id bigint NOT NULL,
    subject text NOT NULL,
    ad_id bigint NOT NULL CHECK(ad_id>0),
    treatment boolean NOT NULL,
    created_ms bigint NOT NULL,
    intent text NOT NULL CHECK(intent ~ '^[a-f0-9]{64}$'),
    PRIMARY KEY(scope,operation_id),
    UNIQUE(scope,operation_id,trial,source,advertiser_id,subject,ad_id,treatment),
    FOREIGN KEY(scope,trial,source,advertiser_id) REFERENCES ad_trial_v1.policy(scope,trial,source,advertiser_id),
    FOREIGN KEY(scope,trial,subject,treatment) REFERENCES ad_trial_v1.participant(scope,trial,subject,treatment)
);
COMMENT ON TABLE ad_trial_v1.opportunity IS '相同试验用户多次触达沿用同一投放臂，原命令不可换载荷';
COMMENT ON COLUMN ad_trial_v1.opportunity.scope IS '隔离范围';
COMMENT ON COLUMN ad_trial_v1.opportunity.operation_id IS '经内网认证的机会命令';
COMMENT ON COLUMN ad_trial_v1.opportunity.trial IS '试验版本';
COMMENT ON COLUMN ad_trial_v1.opportunity.source IS '交付客户端来源';
COMMENT ON COLUMN ad_trial_v1.opportunity.advertiser_id IS '广告主标识';
COMMENT ON COLUMN ad_trial_v1.opportunity.subject IS '主体引用';
COMMENT ON COLUMN ad_trial_v1.opportunity.ad_id IS '本次最终候选广告';
COMMENT ON COLUMN ad_trial_v1.opportunity.treatment IS '继承首次入组的投放资格';
COMMENT ON COLUMN ad_trial_v1.opportunity.created_ms IS '受理时间';
COMMENT ON COLUMN ad_trial_v1.opportunity.intent IS '请求、槽位、分值与候选的规范摘要';

CREATE TABLE ad_trial_v1.outcome (
    scope text NOT NULL,
    trial text NOT NULL,
    subject text NOT NULL,
    outcome_source text NOT NULL,
    observation_id text NOT NULL,
    result boolean NOT NULL,
    occurred_ms bigint,
    watermark_ms bigint NOT NULL,
    evidence text NOT NULL CHECK(evidence ~ '^[a-f0-9]{64}$'),
    accepted_ms bigint NOT NULL,
    PRIMARY KEY(scope,trial,subject),
    UNIQUE(scope,outcome_source,observation_id),
    CHECK(result=(occurred_ms IS NOT NULL)),
    FOREIGN KEY(scope,trial,subject) REFERENCES ad_trial_v1.participant(scope,trial,subject)
);
COMMENT ON TABLE ad_trial_v1.outcome IS '独立业务来源给出的完整观察结果，未观测不得补零';
COMMENT ON COLUMN ad_trial_v1.outcome.scope IS '隔离范围';
COMMENT ON COLUMN ad_trial_v1.outcome.trial IS '试验版本';
COMMENT ON COLUMN ad_trial_v1.outcome.subject IS '主体引用';
COMMENT ON COLUMN ad_trial_v1.outcome.outcome_source IS '可信业务采集来源';
COMMENT ON COLUMN ad_trial_v1.outcome.observation_id IS '原始命令号';
COMMENT ON COLUMN ad_trial_v1.outcome.result IS '成熟窗口内是否有业务结果';
COMMENT ON COLUMN ad_trial_v1.outcome.occurred_ms IS '阳性结果的实际发生时刻';
COMMENT ON COLUMN ad_trial_v1.outcome.watermark_ms IS '已核对无缺口的结果水位';
COMMENT ON COLUMN ad_trial_v1.outcome.evidence IS '业务核对凭据摘要';
COMMENT ON COLUMN ad_trial_v1.outcome.accepted_ms IS '独立观测受理时刻';

CREATE INDEX trial_opportunities ON ad_trial_v1.opportunity(scope,trial,subject,created_ms);
CREATE INDEX trial_maturity ON ad_trial_v1.participant(scope,trial,mature_ms);

CREATE FUNCTION ad_trial_v1.immutable() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_TABLE_NAME='policy' AND TG_OP='UPDATE'
        AND (to_jsonb(OLD)-ARRAY['admission','observation','review'])=(to_jsonb(NEW)-ARRAY['admission','observation','review']) THEN
        RETURN NEW;
    END IF;
    RAISE EXCEPTION 'immutable trial evidence' USING ERRCODE='23514';
END $$;
CREATE TRIGGER protect_policy BEFORE UPDATE OR DELETE ON ad_trial_v1.policy
FOR EACH ROW EXECUTE FUNCTION ad_trial_v1.immutable();
CREATE TRIGGER protect_participant BEFORE UPDATE OR DELETE ON ad_trial_v1.participant
FOR EACH ROW EXECUTE FUNCTION ad_trial_v1.immutable();
CREATE TRIGGER protect_opportunity BEFORE UPDATE OR DELETE ON ad_trial_v1.opportunity
FOR EACH ROW EXECUTE FUNCTION ad_trial_v1.immutable();
CREATE TRIGGER protect_outcome BEFORE UPDATE OR DELETE ON ad_trial_v1.outcome
FOR EACH ROW EXECUTE FUNCTION ad_trial_v1.immutable();

CREATE TABLE ad_trial_v1.activity (
    scope text NOT NULL,
    operation_id text NOT NULL,
    trial text NOT NULL,
    source text NOT NULL,
    advertiser_id bigint NOT NULL,
    subject text NOT NULL,
    ad_id bigint NOT NULL,
    treatment boolean NOT NULL DEFAULT true CHECK(treatment),
    kind text NOT NULL CHECK(kind IN ('RESERVE','VISIBLE','CHARGE','RELEASE')),
    amount_micros bigint NOT NULL CHECK(amount_micros>=0),
    at_ms bigint NOT NULL,
    PRIMARY KEY(scope,operation_id,kind),
    FOREIGN KEY(scope,operation_id,trial,source,advertiser_id,subject,ad_id,treatment) REFERENCES ad_trial_v1.opportunity(scope,operation_id,trial,source,advertiser_id,subject,ad_id,treatment),
    CHECK((kind='VISIBLE')=(amount_micros=0))
);
COMMENT ON TABLE ad_trial_v1.activity IS '由交付事务同步写入的投放组活动，控制组在外键层无资格';
COMMENT ON COLUMN ad_trial_v1.activity.scope IS '隔离范围';
COMMENT ON COLUMN ad_trial_v1.activity.operation_id IS '原机会命令';
COMMENT ON COLUMN ad_trial_v1.activity.trial IS '试验版本';
COMMENT ON COLUMN ad_trial_v1.activity.source IS '受权客户端';
COMMENT ON COLUMN ad_trial_v1.activity.advertiser_id IS '广告主';
COMMENT ON COLUMN ad_trial_v1.activity.subject IS '用户引用';
COMMENT ON COLUMN ad_trial_v1.activity.ad_id IS '最终广告';
COMMENT ON COLUMN ad_trial_v1.activity.treatment IS '只有投放组可登记';
COMMENT ON COLUMN ad_trial_v1.activity.kind IS '预占、可见、入账或释放';
COMMENT ON COLUMN ad_trial_v1.activity.amount_micros IS '金额，单位为百万分之一元';
COMMENT ON COLUMN ad_trial_v1.activity.at_ms IS '受理时间';

CREATE UNIQUE INDEX one_trial_terminal ON ad_trial_v1.activity(scope,operation_id) WHERE kind IN ('CHARGE','RELEASE');
CREATE TRIGGER protect_activity BEFORE UPDATE OR DELETE ON ad_trial_v1.activity
FOR EACH ROW EXECUTE FUNCTION ad_trial_v1.immutable();
