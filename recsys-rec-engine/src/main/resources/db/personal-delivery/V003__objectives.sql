CREATE TABLE personal_delivery_v1.objective_release (
    scope text NOT NULL,
    source text NOT NULL,
    policy text NOT NULL,
    experiment text NOT NULL,
    manifest text NOT NULL CHECK(manifest ~ '^[a-f0-9]{64}$'),
    approval text NOT NULL CHECK(length(approval) BETWEEN 1 AND 120),
    enabled boolean NOT NULL DEFAULT false,
    valid_until timestamptz NOT NULL,
    PRIMARY KEY(scope,source,policy,experiment),
    FOREIGN KEY(scope,source,policy) REFERENCES personal_delivery_v1.policy(scope,source,version)
);
COMMENT ON TABLE personal_delivery_v1.objective_release IS '按策略和实验固定隔离多目标清单，默认停用';
COMMENT ON COLUMN personal_delivery_v1.objective_release.scope IS '所属部署';
COMMENT ON COLUMN personal_delivery_v1.objective_release.source IS '试点客户端';
COMMENT ON COLUMN personal_delivery_v1.objective_release.policy IS '允许测量的隔离政策';
COMMENT ON COLUMN personal_delivery_v1.objective_release.experiment IS '目标实验版本';
COMMENT ON COLUMN personal_delivery_v1.objective_release.manifest IS '五目标制品清单摘要';
COMMENT ON COLUMN personal_delivery_v1.objective_release.approval IS '测量及试验批准引用';
COMMENT ON COLUMN personal_delivery_v1.objective_release.enabled IS '新计算和最终提交总开关';
COMMENT ON COLUMN personal_delivery_v1.objective_release.valid_until IS '试点截止时间';

CREATE TABLE personal_delivery_v1.objective_attempt (
    delivery_id uuid PRIMARY KEY REFERENCES personal_delivery_v1.delivery(delivery_id),
    manifest text NOT NULL CHECK(manifest ~ '^[a-f0-9]{64}$'),
    outcome text NOT NULL CHECK(outcome IN ('APPLIED','NOT_READY','INCOMPLETE','FAILED'))
);
COMMENT ON TABLE personal_delivery_v1.objective_attempt IS '本人交付实际使用的多目标版本和回退原因';
COMMENT ON COLUMN personal_delivery_v1.objective_attempt.delivery_id IS '原交付号';
COMMENT ON COLUMN personal_delivery_v1.objective_attempt.manifest IS '本次尝试的不可变清单';
COMMENT ON COLUMN personal_delivery_v1.objective_attempt.outcome IS '实际采用或回退原因';

CREATE TABLE personal_delivery_v1.objective_score (
    scope text NOT NULL,
    delivery_id uuid NOT NULL REFERENCES personal_delivery_v1.objective_attempt(delivery_id),
    item_id bigint NOT NULL,
    click double precision NOT NULL CHECK(click BETWEEN 0 AND 1),
    watched double precision NOT NULL CHECK(watched BETWEEN 0 AND 1),
    completed double precision NOT NULL CHECK(completed BETWEEN 0 AND 1),
    favorite double precision NOT NULL CHECK(favorite BETWEEN 0 AND 1),
    repeat_penalty double precision NOT NULL CHECK(repeat_penalty BETWEEN 0 AND 1),
    fatigue_penalty double precision NOT NULL CHECK(fatigue_penalty BETWEEN 0 AND 1),
    PRIMARY KEY(delivery_id,item_id),
    FOREIGN KEY(scope,delivery_id,item_id) REFERENCES personal_delivery_v1.delivery_snapshot(scope,delivery_id,item_id)
);
COMMENT ON TABLE personal_delivery_v1.objective_score IS '仅保存交付时已准入物品的五目标贡献，不持久化原始兴趣或播放';
COMMENT ON COLUMN personal_delivery_v1.objective_score.scope IS '所属部署';
COMMENT ON COLUMN personal_delivery_v1.objective_score.delivery_id IS '目标尝试';
COMMENT ON COLUMN personal_delivery_v1.objective_score.item_id IS '已交付物品';
COMMENT ON COLUMN personal_delivery_v1.objective_score.click IS '加权点击概率';
COMMENT ON COLUMN personal_delivery_v1.objective_score.watched IS '加权期望观看比例';
COMMENT ON COLUMN personal_delivery_v1.objective_score.completed IS '加权完播概率';
COMMENT ON COLUMN personal_delivery_v1.objective_score.favorite IS '加权收藏概率';
COMMENT ON COLUMN personal_delivery_v1.objective_score.repeat_penalty IS '重复交付扣减';
COMMENT ON COLUMN personal_delivery_v1.objective_score.fatigue_penalty IS '会话同类疲劳扣减';
