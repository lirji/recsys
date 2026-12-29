CREATE SCHEMA finance_v1;
COMMENT ON SCHEMA finance_v1 IS '演练凭证与资金占用，固定 CNY 和隔离渠道';
CREATE TABLE finance_v1.account (
    scope text NOT NULL,
    advertiser_id bigint NOT NULL CHECK(advertiser_id>0),
    currency text NOT NULL CHECK(currency='CNY'),
    traffic text NOT NULL CHECK(traffic='ISOLATED'),
    approval text NOT NULL CHECK(length(approval)>0),
    first_day integer NOT NULL CHECK(first_day>0),
    closed_day integer,
    version bigint NOT NULL DEFAULT 0 CHECK(version>=0),
    posted bigint NOT NULL DEFAULT 0 CHECK(posted>=0),
    held bigint NOT NULL DEFAULT 0 CHECK(held>=0),
    refunding bigint NOT NULL DEFAULT 0 CHECK(refunding>=0),
    incoming bigint NOT NULL DEFAULT 0 CHECK(incoming>=0),
    creating boolean NOT NULL DEFAULT false,
    dispatching boolean NOT NULL DEFAULT false,
    delivering boolean NOT NULL DEFAULT false,
    PRIMARY KEY(scope,advertiser_id),
    CHECK(held+refunding<=posted AND posted+incoming<=9000000000000000),
    CHECK(closed_day IS NULL OR closed_day>=first_day)
);
COMMENT ON TABLE finance_v1.account IS '隔离资金账户，只允许从零期初开始，金额均为微元';
COMMENT ON COLUMN finance_v1.account.scope IS '隔离范围';
COMMENT ON COLUMN finance_v1.account.advertiser_id IS '所属广告主及账户号';
COMMENT ON COLUMN finance_v1.account.currency IS '结算币种';
COMMENT ON COLUMN finance_v1.account.traffic IS '仅隔离执行';
COMMENT ON COLUMN finance_v1.account.approval IS '开户依据';
COMMENT ON COLUMN finance_v1.account.first_day IS '首个上海自然日距纪元天数';
COMMENT ON COLUMN finance_v1.account.closed_day IS '最近结清日';
COMMENT ON COLUMN finance_v1.account.version IS '所有资金事件的单调版本';
COMMENT ON COLUMN finance_v1.account.posted IS '已入账余额';
COMMENT ON COLUMN finance_v1.account.held IS '广告预占';
COMMENT ON COLUMN finance_v1.account.refunding IS '待退保留';
COMMENT ON COLUMN finance_v1.account.incoming IS '充值与冲正在途';
COMMENT ON COLUMN finance_v1.account.creating IS '新建与同意开关';
COMMENT ON COLUMN finance_v1.account.dispatching IS '新渠道指令开关';
COMMENT ON COLUMN finance_v1.account.delivering IS '广告预占开关';

CREATE TABLE finance_v1.command (
    scope text NOT NULL,
    advertiser_id bigint NOT NULL CHECK(advertiser_id>0),
    command_id text NOT NULL,
    intent text NOT NULL,
    actor text NOT NULL,
    action text NOT NULL CHECK(action IN ('TOP_UP','REFUND','REVERSE','APPROVE','REJECT')),
    amount bigint NOT NULL CHECK(amount>0),
    original text,
    reason text NOT NULL,
    expected_version bigint NOT NULL,
    condition_sha text NOT NULL,
    target text,
    state text NOT NULL CHECK(state IN ('REVIEW','REJECTED','QUEUED','UNKNOWN','POSTED','DECLINED','APPLIED')),
    submitted_ms bigint NOT NULL,
    updated_ms bigint NOT NULL,
    PRIMARY KEY(scope,advertiser_id,command_id),
    UNIQUE(scope,advertiser_id,target),
    FOREIGN KEY(scope,advertiser_id,target) REFERENCES finance_v1.command,
    CHECK((action IN ('APPROVE','REJECT'))=(target IS NOT NULL)),
    CHECK((target IS NOT NULL)=(state='APPLIED')),
    FOREIGN KEY(scope,advertiser_id) REFERENCES finance_v1.account
);
COMMENT ON TABLE finance_v1.command IS '原申请与复核命令共用去重空间';
COMMENT ON COLUMN finance_v1.command.scope IS '隔离范围';
COMMENT ON COLUMN finance_v1.command.advertiser_id IS '所属广告主及账户号';
COMMENT ON COLUMN finance_v1.command.command_id IS '原号';
COMMENT ON COLUMN finance_v1.command.intent IS '原始命令摘要';
COMMENT ON COLUMN finance_v1.command.actor IS '经办或复核主体摘要';
COMMENT ON COLUMN finance_v1.command.action IS '资金动作';
COMMENT ON COLUMN finance_v1.command.amount IS '确认的申请金额';
COMMENT ON COLUMN finance_v1.command.original IS '退款或冲正所指向的原凭证';
COMMENT ON COLUMN finance_v1.command.reason IS '原因码';
COMMENT ON COLUMN finance_v1.command.expected_version IS '提交前账户版本';
COMMENT ON COLUMN finance_v1.command.condition_sha IS '需复核的完整条件';
COMMENT ON COLUMN finance_v1.command.target IS '复核引用的申请编号';
COMMENT ON COLUMN finance_v1.command.state IS '审批、渠道与入账状态';
COMMENT ON COLUMN finance_v1.command.submitted_ms IS '受理时间';
COMMENT ON COLUMN finance_v1.command.updated_ms IS '最近推进时间';

CREATE TABLE finance_v1.dispatch (
    scope text NOT NULL,
    advertiser_id bigint NOT NULL CHECK(advertiser_id>0),
    command_id text NOT NULL,
    next_ms bigint NOT NULL,
    attempts integer NOT NULL DEFAULT 0 CHECK(attempts>=0),
    done boolean NOT NULL DEFAULT false,
    PRIMARY KEY(scope,advertiser_id,command_id),
    FOREIGN KEY(scope,advertiser_id,command_id) REFERENCES finance_v1.command,
    FOREIGN KEY(scope,advertiser_id) REFERENCES finance_v1.account
);
COMMENT ON TABLE finance_v1.dispatch IS '与复核同事务受理的隔离渠道待办';
COMMENT ON COLUMN finance_v1.dispatch.scope IS '隔离范围';
COMMENT ON COLUMN finance_v1.dispatch.advertiser_id IS '所属广告主及账户号';
COMMENT ON COLUMN finance_v1.dispatch.command_id IS '审核通过的资金业务号';
COMMENT ON COLUMN finance_v1.dispatch.next_ms IS '下次可查或发送时间';
COMMENT ON COLUMN finance_v1.dispatch.attempts IS '已尝试次数';
COMMENT ON COLUMN finance_v1.dispatch.done IS '已经获得终态';

CREATE TABLE finance_v1.journal (
    scope text NOT NULL,
    advertiser_id bigint NOT NULL CHECK(advertiser_id>0),
    entry_id text NOT NULL,
    kind text NOT NULL CHECK(kind IN ('TOP_UP','REFUND','CHARGE','REVERSE')),
    amount bigint NOT NULL CHECK(amount>0),
    debit text NOT NULL,
    credit text NOT NULL,
    original text,
    proof text NOT NULL,
    day_id integer NOT NULL,
    at_ms bigint NOT NULL,
    version bigint NOT NULL CHECK(version>0),
    PRIMARY KEY(scope,advertiser_id,entry_id),
    UNIQUE(scope,advertiser_id,version),
    FOREIGN KEY(scope,advertiser_id,original) REFERENCES finance_v1.journal,
    CHECK((kind IN ('REFUND','REVERSE'))=(original IS NOT NULL)),
    CHECK((kind='TOP_UP' AND debit='CLEARING' AND credit='LIABILITY')
       OR (kind='REFUND' AND debit='LIABILITY' AND credit='CLEARING')
       OR (kind='CHARGE' AND debit='LIABILITY' AND credit='REVENUE')
       OR (kind='REVERSE' AND debit='REVENUE' AND credit='LIABILITY')),
    FOREIGN KEY(scope,advertiser_id) REFERENCES finance_v1.account
);
COMMENT ON TABLE finance_v1.journal IS '不可变双边凭证，每行借与贷使用同一金额';
COMMENT ON COLUMN finance_v1.journal.scope IS '隔离范围';
COMMENT ON COLUMN finance_v1.journal.advertiser_id IS '所属广告主及账户号';
COMMENT ON COLUMN finance_v1.journal.entry_id IS '业务唯一凭证';
COMMENT ON COLUMN finance_v1.journal.kind IS '分录业务类型';
COMMENT ON COLUMN finance_v1.journal.amount IS '两侧相同微元金额';
COMMENT ON COLUMN finance_v1.journal.debit IS '借方科目';
COMMENT ON COLUMN finance_v1.journal.credit IS '贷方科目';
COMMENT ON COLUMN finance_v1.journal.original IS '被调整或退款的原凭证';
COMMENT ON COLUMN finance_v1.journal.proof IS '渠道、结算或审批凭据摘要';
COMMENT ON COLUMN finance_v1.journal.day_id IS '记账日';
COMMENT ON COLUMN finance_v1.journal.at_ms IS '入账时刻';
COMMENT ON COLUMN finance_v1.journal.version IS '入账后账户版本';

CREATE TABLE finance_v1.movement (
    scope text NOT NULL,
    advertiser_id bigint NOT NULL CHECK(advertiser_id>0),
    version bigint NOT NULL,
    ref text NOT NULL,
    kind text NOT NULL,
    posted bigint NOT NULL,
    held bigint NOT NULL,
    refunding bigint NOT NULL,
    incoming bigint NOT NULL,
    day_id integer NOT NULL,
    at_ms bigint NOT NULL,
    PRIMARY KEY(scope,advertiser_id,version),
    UNIQUE(scope,advertiser_id,ref,kind),
    FOREIGN KEY(scope,advertiser_id) REFERENCES finance_v1.account
);
COMMENT ON TABLE finance_v1.movement IS '资金分区逐版变更，同时作为不可变本地事件源';
COMMENT ON COLUMN finance_v1.movement.scope IS '隔离范围';
COMMENT ON COLUMN finance_v1.movement.advertiser_id IS '所属广告主及账户号';
COMMENT ON COLUMN finance_v1.movement.version IS '变更后账户版本';
COMMENT ON COLUMN finance_v1.movement.ref IS '操作引用';
COMMENT ON COLUMN finance_v1.movement.kind IS '变化原因';
COMMENT ON COLUMN finance_v1.movement.posted IS '入账增量';
COMMENT ON COLUMN finance_v1.movement.held IS '预占增量';
COMMENT ON COLUMN finance_v1.movement.refunding IS '退款暂留增量';
COMMENT ON COLUMN finance_v1.movement.incoming IS '在途流入增量';
COMMENT ON COLUMN finance_v1.movement.day_id IS '记账日';
COMMENT ON COLUMN finance_v1.movement.at_ms IS '变更时间';

CREATE TABLE finance_v1.statement (
    scope text NOT NULL,
    advertiser_id bigint NOT NULL CHECK(advertiser_id>0),
    day_id integer NOT NULL,
    opening bigint NOT NULL,
    inflow bigint NOT NULL,
    outflow bigint NOT NULL,
    closing bigint NOT NULL,
    difference bigint NOT NULL,
    unmatched bigint NOT NULL,
    state text NOT NULL CHECK(state IN ('OPEN','CLOSED')),
    proof text NOT NULL,
    checked_ms bigint NOT NULL,
    PRIMARY KEY(scope,advertiser_id,day_id),
    CHECK(state<>'CLOSED' OR (difference=0 AND unmatched=0 AND closing>=0 AND opening+inflow-outflow=closing)),
    FOREIGN KEY(scope,advertiser_id) REFERENCES finance_v1.account
);
COMMENT ON TABLE finance_v1.statement IS '上海日末结算核查记录，差异保留到复核成功';
COMMENT ON COLUMN finance_v1.statement.scope IS '隔离范围';
COMMENT ON COLUMN finance_v1.statement.advertiser_id IS '所属广告主及账户号';
COMMENT ON COLUMN finance_v1.statement.day_id IS '核对日期';
COMMENT ON COLUMN finance_v1.statement.opening IS '上日已核对结余';
COMMENT ON COLUMN finance_v1.statement.inflow IS '当日入账流入';
COMMENT ON COLUMN finance_v1.statement.outflow IS '当日入账流出';
COMMENT ON COLUMN finance_v1.statement.closing IS '当日结余';
COMMENT ON COLUMN finance_v1.statement.difference IS '日记账与资金事件差异';
COMMENT ON COLUMN finance_v1.statement.unmatched IS '缺失、矛盾或未知回执行数';
COMMENT ON COLUMN finance_v1.statement.state IS '核对状态';
COMMENT ON COLUMN finance_v1.statement.proof IS '最近核对依据';
COMMENT ON COLUMN finance_v1.statement.checked_ms IS '最近核对时间';

CREATE UNIQUE INDEX one_reversal ON finance_v1.journal(scope,advertiser_id,original) WHERE kind='REVERSE';
CREATE INDEX pending_finance ON finance_v1.command(scope,advertiser_id,state,original);
CREATE INDEX finance_ready ON finance_v1.dispatch(scope,next_ms,advertiser_id,command_id) WHERE NOT done;
CREATE INDEX finance_period ON finance_v1.journal(scope,advertiser_id,day_id,version);
CREATE INDEX change_period ON finance_v1.movement(scope,advertiser_id,day_id);

CREATE SCHEMA isolated_channel_v1;
COMMENT ON SCHEMA isolated_channel_v1 IS '独立提交的渠道替身，禁接真实支付';
CREATE TABLE isolated_channel_v1.result (
    scope text NOT NULL,
    advertiser_id bigint NOT NULL,
    command_id text NOT NULL,
    action text NOT NULL CHECK(action IN ('TOP_UP','REFUND')),
    amount bigint NOT NULL CHECK(amount>0),
    condition_sha text NOT NULL,
    success boolean NOT NULL,
    proof text NOT NULL,
    at_ms bigint NOT NULL,
    PRIMARY KEY(scope,advertiser_id,command_id)
);
COMMENT ON TABLE isolated_channel_v1.result IS '渠道替身原业务号的唯一执行与查询结果';
COMMENT ON COLUMN isolated_channel_v1.result.scope IS '演练范围';
COMMENT ON COLUMN isolated_channel_v1.result.advertiser_id IS '账户';
COMMENT ON COLUMN isolated_channel_v1.result.command_id IS '渠道业务号';
COMMENT ON COLUMN isolated_channel_v1.result.action IS '渠道方向';
COMMENT ON COLUMN isolated_channel_v1.result.amount IS '渠道微元金额';
COMMENT ON COLUMN isolated_channel_v1.result.condition_sha IS '实际受理的审批摘要';
COMMENT ON COLUMN isolated_channel_v1.result.success IS '渠道成功或明确失败';
COMMENT ON COLUMN isolated_channel_v1.result.proof IS '渠道回执摘要';
COMMENT ON COLUMN isolated_channel_v1.result.at_ms IS '渠道确认时刻';

CREATE TABLE isolated_channel_v1.report (
    scope text NOT NULL,
    advertiser_id bigint NOT NULL,
    command_id text NOT NULL,
    day_id integer NOT NULL,
    action text NOT NULL,
    amount bigint NOT NULL,
    proof text NOT NULL,
    PRIMARY KEY(scope,advertiser_id,command_id)
);
COMMENT ON TABLE isolated_channel_v1.report IS '渠道单独交付的对账行';
COMMENT ON COLUMN isolated_channel_v1.report.scope IS '演练范围';
COMMENT ON COLUMN isolated_channel_v1.report.advertiser_id IS '账户';
COMMENT ON COLUMN isolated_channel_v1.report.command_id IS '渠道业务号';
COMMENT ON COLUMN isolated_channel_v1.report.day_id IS '渠道记账日期';
COMMENT ON COLUMN isolated_channel_v1.report.action IS '渠道方向';
COMMENT ON COLUMN isolated_channel_v1.report.amount IS '渠道微元金额';
COMMENT ON COLUMN isolated_channel_v1.report.proof IS '渠道回执摘要';

CREATE OR REPLACE FUNCTION finance_v1.guard() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_TABLE_NAME='statement' AND TG_OP='UPDATE' THEN
        IF OLD.state='OPEN' THEN RETURN NEW; END IF;
    END IF;
    RAISE EXCEPTION 'immutable journal or receipt';
END;
$$;
CREATE TRIGGER journal_append BEFORE UPDATE OR DELETE ON finance_v1.journal
FOR EACH ROW EXECUTE FUNCTION finance_v1.guard();
CREATE TRIGGER movement_append BEFORE UPDATE OR DELETE ON finance_v1.movement
FOR EACH ROW EXECUTE FUNCTION finance_v1.guard();
CREATE TRIGGER statement_final BEFORE UPDATE OR DELETE ON finance_v1.statement
FOR EACH ROW EXECUTE FUNCTION finance_v1.guard();
CREATE TRIGGER channel_final BEFORE UPDATE OR DELETE ON isolated_channel_v1.result
FOR EACH ROW EXECUTE FUNCTION finance_v1.guard();
CREATE TRIGGER report_final BEFORE UPDATE OR DELETE ON isolated_channel_v1.report
FOR EACH ROW EXECUTE FUNCTION finance_v1.guard();
