-- 来源方在确认整批数据已应用删除后登记；投影账户只能读取，不推断缺省水位。
CREATE TABLE jobs_v1.feature_source_head (
    scope text PRIMARY KEY CHECK (scope ~ '^[a-zA-Z0-9_-]{1,48}$'),
    plan_id text NOT NULL REFERENCES jobs_v1.plan(plan_id),
    delete_watermark bigint NOT NULL CHECK (delete_watermark >= 0)
);
COMMENT ON TABLE jobs_v1.feature_source_head IS '来源方当前授权的全量特征计划，撤销时移除该范围记录';
COMMENT ON COLUMN jobs_v1.feature_source_head.scope IS '授权业务范围';
COMMENT ON COLUMN jobs_v1.feature_source_head.plan_id IS '已应用删除的全量评分样本计划摘要';
COMMENT ON COLUMN jobs_v1.feature_source_head.delete_watermark IS '来源方确认的删除修订水位，零也须显式登记';

CREATE TABLE jobs_v1.feature_generation (
    scope text NOT NULL,
    generation uuid NOT NULL,
    run_id uuid NOT NULL REFERENCES jobs_v1.build_output(run_id),
    source_sha text NOT NULL CHECK (source_sha ~ '^[0-9a-f]{64}$'),
    definition_sha text NOT NULL CHECK (definition_sha ~ '^[0-9a-f]{64}$'),
    calculation_sha text NOT NULL CHECK (calculation_sha ~ '^[0-9a-f]{64}$'),
    cutoff_ms bigint NOT NULL CHECK (cutoff_ms > 0),
    offsets_sha text NOT NULL CHECK (offsets_sha ~ '^[0-9a-f]{64}$'),
    delete_watermark bigint NOT NULL CHECK (delete_watermark >= 0),
    state text NOT NULL CHECK (state IN ('BUILDING','FAILED','BACKFILLED')),
    claim_until timestamptz NOT NULL DEFAULT clock_timestamp()+interval '10 minutes',
    manifest_sha text CHECK (manifest_sha ~ '^[0-9a-f]{64}$'),
    expires_at timestamptz,
    PRIMARY KEY(scope,generation),
    CHECK ((state='BACKFILLED' AND manifest_sha IS NOT NULL AND expires_at IS NOT NULL)
        OR (state!='BACKFILLED' AND manifest_sha IS NULL AND expires_at IS NULL))
);
CREATE UNIQUE INDEX feature_generation_live ON jobs_v1.feature_generation(run_id) WHERE state!='FAILED';
CREATE INDEX feature_generation_lookup ON jobs_v1.feature_generation(scope,run_id,state);
COMMENT ON TABLE jobs_v1.feature_generation IS '冻结样本全量投影尝试，封存后仍须对照和审批';
COMMENT ON COLUMN jobs_v1.feature_generation.scope IS '来源计划的业务范围';
COMMENT ON COLUMN jobs_v1.feature_generation.generation IS '本次独占的 Redis 代号';
COMMENT ON COLUMN jobs_v1.feature_generation.run_id IS '已成功的样本运行';
COMMENT ON COLUMN jobs_v1.feature_generation.source_sha IS '成功运行的有序分片清单摘要';
COMMENT ON COLUMN jobs_v1.feature_generation.definition_sha IS '消费者字段顺序与版本摘要';
COMMENT ON COLUMN jobs_v1.feature_generation.calculation_sha IS '聚合算法与反馈规则摘要';
COMMENT ON COLUMN jobs_v1.feature_generation.cutoff_ms IS '包含边界的评分截点，毫秒';
COMMENT ON COLUMN jobs_v1.feature_generation.offsets_sha IS '全量特征分片的范围与签名摘要';
COMMENT ON COLUMN jobs_v1.feature_generation.delete_watermark IS '领取时来源方确认的删除修订水位';
COMMENT ON COLUMN jobs_v1.feature_generation.state IS '构建中、失败或已回填，均不授权切流';
COMMENT ON COLUMN jobs_v1.feature_generation.claim_until IS '首次写入时限，超时后只能复核或放弃';
COMMENT ON COLUMN jobs_v1.feature_generation.manifest_sha IS '回读验证通过的 Redis 清单摘要';
COMMENT ON COLUMN jobs_v1.feature_generation.expires_at IS 'Redis 清单到期时刻';
