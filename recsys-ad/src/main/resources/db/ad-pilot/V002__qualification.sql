CREATE TABLE ad_pilot_v1.placement (
    scope text NOT NULL,
    source text NOT NULL CHECK(source ~ '^[a-f0-9]{64}$'),
    placement text NOT NULL,
    approval text NOT NULL CHECK(length(approval)>0),
    traffic text NOT NULL CHECK(traffic='ISOLATED'),
    charge text NOT NULL CHECK(charge IN ('CPM','CPC','CPA')),
    keyword text NOT NULL CHECK(length(keyword) BETWEEN 1 AND 80),
    floor_micros bigint NOT NULL CHECK(floor_micros BETWEEN 1 AND 1000000000000),
    per_ad integer NOT NULL CHECK(per_ad BETWEEN 1 AND 100),
    per_owner integer NOT NULL CHECK(per_owner BETWEEN 1 AND 1000),
    trial text,
    trial_owner bigint,
    issuing boolean NOT NULL DEFAULT false,
    receiving boolean NOT NULL DEFAULT false,
    PRIMARY KEY(scope,source,placement),
    CHECK((trial IS NULL)=(trial_owner IS NULL)),
    CHECK(trial_owner IS NULL OR trial_owner>0)
);
COMMENT ON TABLE ad_pilot_v1.placement IS '按客户端和位置批准的单次签发策略';
COMMENT ON COLUMN ad_pilot_v1.placement.scope IS '隔离范围';
COMMENT ON COLUMN ad_pilot_v1.placement.source IS '从已签名个人身份恢复的来源';
COMMENT ON COLUMN ad_pilot_v1.placement.placement IS '版位与策略版本';
COMMENT ON COLUMN ad_pilot_v1.placement.approval IS '批准引用';
COMMENT ON COLUMN ad_pilot_v1.placement.traffic IS '流量边界';
COMMENT ON COLUMN ad_pilot_v1.placement.charge IS '冻结收费事件';
COMMENT ON COLUMN ad_pilot_v1.placement.keyword IS '服务端匹配主题';
COMMENT ON COLUMN ad_pilot_v1.placement.floor_micros IS '最低报价微元';
COMMENT ON COLUMN ad_pilot_v1.placement.per_ad IS '单日同主体同广告上限';
COMMENT ON COLUMN ad_pilot_v1.placement.per_owner IS '单日同主体同广告主上限';
COMMENT ON COLUMN ad_pilot_v1.placement.trial IS '可选独立试验编号';
COMMENT ON COLUMN ad_pilot_v1.placement.trial_owner IS '仅允许试验广告主';
COMMENT ON COLUMN ad_pilot_v1.placement.issuing IS '新资格签发开关';
COMMENT ON COLUMN ad_pilot_v1.placement.receiving IS '测量受理开关';

CREATE TABLE ad_pilot_v1.member (
    scope text NOT NULL,
    source text NOT NULL,
    subject text NOT NULL,
    user_id bigint NOT NULL CHECK(user_id>0),
    audience_id bigint,
    approval text NOT NULL CHECK(length(approval)>0),
    active boolean NOT NULL DEFAULT false,
    PRIMARY KEY(scope,source,subject),
    UNIQUE(scope,source,user_id)
);
COMMENT ON TABLE ad_pilot_v1.member IS '独立批准的可签发主体，按归属和已验证客户端绑定';
COMMENT ON COLUMN ad_pilot_v1.member.scope IS '隔离范围';
COMMENT ON COLUMN ad_pilot_v1.member.source IS '客户端摘要';
COMMENT ON COLUMN ad_pilot_v1.member.subject IS '主体摘要';
COMMENT ON COLUMN ad_pilot_v1.member.user_id IS '内部候选身份';
COMMENT ON COLUMN ad_pilot_v1.member.audience_id IS '独立核准人群编号';
COMMENT ON COLUMN ad_pilot_v1.member.approval IS '试点许可';
COMMENT ON COLUMN ad_pilot_v1.member.active IS '许可有效';

CREATE TABLE ad_pilot_v1.operation (
    scope text NOT NULL,
    op_id text NOT NULL,
    source text NOT NULL,
    subject text NOT NULL,
    device text NOT NULL,
    placement text NOT NULL,
    context_id text NOT NULL,
    intent text NOT NULL,
    proposal bytea NOT NULL,
    digest text NOT NULL,
    trial text,
    state text NOT NULL CHECK(state IN ('PREPARED','ISSUED','ORGANIC')),
    reason text NOT NULL,
    created_ms bigint NOT NULL,
    deadline_ms bigint NOT NULL,
    PRIMARY KEY(scope,op_id),
    FOREIGN KEY(scope,source,placement) REFERENCES ad_pilot_v1.placement,
    FOREIGN KEY(scope,source,subject) REFERENCES ad_pilot_v1.member,
    UNIQUE(scope,op_id,source,subject)
);
COMMENT ON TABLE ad_pilot_v1.operation IS '不可重抽的最终槽位准备记录';
COMMENT ON COLUMN ad_pilot_v1.operation.scope IS '隔离范围';
COMMENT ON COLUMN ad_pilot_v1.operation.op_id IS '操作号';
COMMENT ON COLUMN ad_pilot_v1.operation.source IS '批准客户端';
COMMENT ON COLUMN ad_pilot_v1.operation.subject IS '试点身份摘要';
COMMENT ON COLUMN ad_pilot_v1.operation.device IS '会话引用';
COMMENT ON COLUMN ad_pilot_v1.operation.placement IS '版本化策略';
COMMENT ON COLUMN ad_pilot_v1.operation.context_id IS '原自然内容操作号';
COMMENT ON COLUMN ad_pilot_v1.operation.intent IS '语义摘要';
COMMENT ON COLUMN ad_pilot_v1.operation.proposal IS '已混排结果、自然回退与报价凭据';
COMMENT ON COLUMN ad_pilot_v1.operation.digest IS '原始字节摘要';
COMMENT ON COLUMN ad_pilot_v1.operation.trial IS '独立试验编号';
COMMENT ON COLUMN ad_pilot_v1.operation.state IS '原号状态';
COMMENT ON COLUMN ad_pilot_v1.operation.reason IS '内部执行原因';
COMMENT ON COLUMN ad_pilot_v1.operation.created_ms IS '准备时间';
COMMENT ON COLUMN ad_pilot_v1.operation.deadline_ms IS '准备有效期';

CREATE TABLE ad_pilot_v1.qualification (
    scope text NOT NULL,
    ref text NOT NULL,
    op_id text NOT NULL,
    source text NOT NULL,
    subject text NOT NULL,
    advertiser_id bigint NOT NULL,
    ad_id bigint NOT NULL,
    campaign_id bigint NOT NULL,
    group_id bigint NOT NULL,
    generation bigint NOT NULL,
    position_no integer NOT NULL CHECK(position_no BETWEEN 1 AND 50),
    charge text NOT NULL CHECK(charge IN ('CPM','CPC','CPA')),
    amount bigint NOT NULL CHECK(amount>0),
    day_id integer NOT NULL,
    issued_ms bigint NOT NULL,
    expires_ms bigint NOT NULL,
    visible_ms bigint,
    state text NOT NULL CHECK(state IN ('HELD','RELEASED','CHARGED')),
    terminal_ms bigint,
    settlement text,
    PRIMARY KEY(scope,ref),
    UNIQUE(scope,op_id),
    FOREIGN KEY(scope,op_id,source,subject) REFERENCES ad_pilot_v1.operation(scope,op_id,source,subject),
    FOREIGN KEY(scope,advertiser_id,generation) REFERENCES ad_pilot_v1.campaign_book,
    CHECK(expires_ms>issued_ms AND expires_ms-issued_ms<=300000),
    CHECK((state='HELD')=(terminal_ms IS NULL)),
    CHECK((state='CHARGED')=(settlement IS NOT NULL)),
    CHECK(visible_ms IS NULL OR (visible_ms>=issued_ms+1000 AND visible_ms<expires_ms)),
    CHECK(state<>'CHARGED' OR visible_ms IS NOT NULL)
);
COMMENT ON TABLE ad_pilot_v1.qualification IS '最终单槽资格与原预占，结清后保留原始引用';
COMMENT ON COLUMN ad_pilot_v1.qualification.scope IS '隔离范围';
COMMENT ON COLUMN ad_pilot_v1.qualification.ref IS '服务端随机资格';
COMMENT ON COLUMN ad_pilot_v1.qualification.op_id IS '原操作号';
COMMENT ON COLUMN ad_pilot_v1.qualification.source IS '获准客户端';
COMMENT ON COLUMN ad_pilot_v1.qualification.subject IS '主体摘要';
COMMENT ON COLUMN ad_pilot_v1.qualification.advertiser_id IS '广告主';
COMMENT ON COLUMN ad_pilot_v1.qualification.ad_id IS '最终广告';
COMMENT ON COLUMN ad_pilot_v1.qualification.campaign_id IS '预占计划';
COMMENT ON COLUMN ad_pilot_v1.qualification.group_id IS '预占组';
COMMENT ON COLUMN ad_pilot_v1.qualification.generation IS '生效计划版本';
COMMENT ON COLUMN ad_pilot_v1.qualification.position_no IS '最终槽位';
COMMENT ON COLUMN ad_pilot_v1.qualification.charge IS '原始计费类型';
COMMENT ON COLUMN ad_pilot_v1.qualification.amount IS '冻结报价微元';
COMMENT ON COLUMN ad_pilot_v1.qualification.day_id IS '预占日';
COMMENT ON COLUMN ad_pilot_v1.qualification.issued_ms IS '签发时间';
COMMENT ON COLUMN ad_pilot_v1.qualification.expires_ms IS '最晚服务端受理时刻';
COMMENT ON COLUMN ad_pilot_v1.qualification.visible_ms IS '首次合法可见';
COMMENT ON COLUMN ad_pilot_v1.qualification.state IS '当前义务';
COMMENT ON COLUMN ad_pilot_v1.qualification.terminal_ms IS '结清时刻';
COMMENT ON COLUMN ad_pilot_v1.qualification.settlement IS '结算事件引用';

CREATE TABLE ad_pilot_v1.receipt (
    scope text NOT NULL,
    command_id text NOT NULL,
    ref text NOT NULL,
    intent text NOT NULL,
    kind text NOT NULL CHECK(kind IN ('VISIBLE','CLICK','RELEASE')),
    accepted boolean NOT NULL,
    accepted_ms bigint NOT NULL,
    PRIMARY KEY(scope,command_id),
    FOREIGN KEY(scope,ref) REFERENCES ad_pilot_v1.qualification
);
COMMENT ON TABLE ad_pilot_v1.receipt IS '可见、点击和未使用释放的唯一受理结果';
COMMENT ON COLUMN ad_pilot_v1.receipt.scope IS '隔离范围';
COMMENT ON COLUMN ad_pilot_v1.receipt.command_id IS '客户端原号';
COMMENT ON COLUMN ad_pilot_v1.receipt.ref IS '资格引用';
COMMENT ON COLUMN ad_pilot_v1.receipt.intent IS '全语义摘要';
COMMENT ON COLUMN ad_pilot_v1.receipt.kind IS '事件类型';
COMMENT ON COLUMN ad_pilot_v1.receipt.accepted IS '首个有效回执';
COMMENT ON COLUMN ad_pilot_v1.receipt.accepted_ms IS '服务端判定时间';

CREATE TABLE ad_pilot_v1.outbox (
    scope text NOT NULL,
    event_id text NOT NULL,
    ref text NOT NULL,
    kind text NOT NULL CHECK(kind IN ('RESERVE','VISIBLE','CHARGE','RELEASE')),
    payload bytea NOT NULL,
    digest text NOT NULL,
    created_ms bigint NOT NULL,
    next_ms bigint NOT NULL,
    attempt integer NOT NULL DEFAULT 0,
    sent_ms bigint,
    PRIMARY KEY(scope,event_id),
    UNIQUE(scope,ref,kind),
    FOREIGN KEY(scope,ref) REFERENCES ad_pilot_v1.qualification
);
COMMENT ON TABLE ad_pilot_v1.outbox IS '随资金变更及可见事务写入的可靠事实';
COMMENT ON COLUMN ad_pilot_v1.outbox.scope IS '隔离范围';
COMMENT ON COLUMN ad_pilot_v1.outbox.event_id IS '消费端唯一键';
COMMENT ON COLUMN ad_pilot_v1.outbox.ref IS '资格引用';
COMMENT ON COLUMN ad_pilot_v1.outbox.kind IS '事实类型';
COMMENT ON COLUMN ad_pilot_v1.outbox.payload IS '可重发的原事件字节';
COMMENT ON COLUMN ad_pilot_v1.outbox.digest IS '字节核对';
COMMENT ON COLUMN ad_pilot_v1.outbox.created_ms IS '事实产生时间';
COMMENT ON COLUMN ad_pilot_v1.outbox.next_ms IS '最早下次推进时间';
COMMENT ON COLUMN ad_pilot_v1.outbox.attempt IS '租约代';
COMMENT ON COLUMN ad_pilot_v1.outbox.sent_ms IS '已确认时间';

CREATE INDEX placement_expires ON ad_pilot_v1.qualification(scope,expires_ms,ref) WHERE state='HELD';
CREATE UNIQUE INDEX placement_one_event ON ad_pilot_v1.receipt(scope,ref,kind) WHERE accepted;
CREATE INDEX placement_frequency ON ad_pilot_v1.qualification(scope,advertiser_id,subject,day_id,ad_id);
CREATE INDEX placement_outbox ON ad_pilot_v1.outbox(scope,next_ms,event_id) WHERE sent_ms IS NULL;
CREATE INDEX placement_undecided ON ad_pilot_v1.operation(scope,deadline_ms) WHERE state='PREPARED';
CREATE INDEX placement_unknown ON ad_pilot_v1.operation(scope,trial,reason) WHERE trial IS NOT NULL;
CREATE TRIGGER immutable_receipt BEFORE UPDATE OR DELETE ON ad_pilot_v1.receipt
FOR EACH ROW EXECUTE FUNCTION finance_v1.guard();

CREATE FUNCTION ad_pilot_v1.protect() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF TG_OP='UPDATE' THEN
   IF TG_TABLE_NAME='placement' AND (to_jsonb(NEW)-'issuing'-'receiving')=(to_jsonb(OLD)-'issuing'-'receiving') THEN RETURN NEW; END IF;
   IF TG_TABLE_NAME='member' AND (to_jsonb(NEW)-'active')=(to_jsonb(OLD)-'active') THEN RETURN NEW; END IF;
   IF TG_TABLE_NAME='operation' AND to_jsonb(OLD)->>'state'='PREPARED' AND to_jsonb(NEW)->>'state'<>'PREPARED'
      AND (to_jsonb(NEW)-'state'-'reason')=(to_jsonb(OLD)-'state'-'reason') THEN RETURN NEW; END IF;
   IF TG_TABLE_NAME='qualification' AND to_jsonb(OLD)->>'state'='HELD'
      AND ((to_jsonb(OLD)->>'visible_ms') IS NULL OR (to_jsonb(OLD)->>'visible_ms') IS NOT DISTINCT FROM (to_jsonb(NEW)->>'visible_ms'))
      AND (to_jsonb(NEW)-'state'-'visible_ms'-'terminal_ms'-'settlement')=
          (to_jsonb(OLD)-'state'-'visible_ms'-'terminal_ms'-'settlement') THEN RETURN NEW; END IF;
   IF TG_TABLE_NAME='outbox' AND (to_jsonb(OLD)->>'sent_ms') IS NULL
      AND (to_jsonb(NEW)-'next_ms'-'attempt'-'sent_ms')=(to_jsonb(OLD)-'next_ms'-'attempt'-'sent_ms') THEN RETURN NEW; END IF;
 END IF;
 RAISE EXCEPTION 'immutable pilot fact';
END;
$$;
COMMENT ON FUNCTION ad_pilot_v1.protect() IS '批准字段、冻结交付与资金终态不可改写';
CREATE TRIGGER protect_placement BEFORE UPDATE OR DELETE ON ad_pilot_v1.placement
FOR EACH ROW EXECUTE FUNCTION ad_pilot_v1.protect();
CREATE TRIGGER protect_member BEFORE UPDATE OR DELETE ON ad_pilot_v1.member
FOR EACH ROW EXECUTE FUNCTION ad_pilot_v1.protect();
CREATE TRIGGER protect_operation BEFORE UPDATE OR DELETE ON ad_pilot_v1.operation
FOR EACH ROW EXECUTE FUNCTION ad_pilot_v1.protect();
CREATE TRIGGER protect_qualification BEFORE UPDATE OR DELETE ON ad_pilot_v1.qualification
FOR EACH ROW EXECUTE FUNCTION ad_pilot_v1.protect();
CREATE TRIGGER protect_outbox BEFORE UPDATE OR DELETE ON ad_pilot_v1.outbox
FOR EACH ROW EXECUTE FUNCTION ad_pilot_v1.protect();
