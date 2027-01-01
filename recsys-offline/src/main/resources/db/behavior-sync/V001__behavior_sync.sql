CREATE TABLE IF NOT EXISTS behavior_sync_checkpoint (
    singleton BOOLEAN PRIMARY KEY DEFAULT TRUE CHECK (singleton),
    source_id TEXT NOT NULL,
    source_fingerprint TEXT NOT NULL,
    epoch BIGINT NOT NULL CHECK (epoch > 0),
    upper_id BIGINT NOT NULL CHECK (upper_id >= 0),
    cursor_id BIGINT NOT NULL DEFAULT 0 CHECK (cursor_id BETWEEN 0 AND upper_id),
    previous_high BIGINT NOT NULL,
    run_id UUID NOT NULL DEFAULT gen_random_uuid(),
    owner TEXT NOT NULL,
    lease_until TIMESTAMPTZ,
    attempt BIGINT NOT NULL DEFAULT 1,
    state TEXT NOT NULL DEFAULT 'RUNNING' CHECK (state IN ('RUNNING','COMPLETE','PAUSED')),
    pages BIGINT NOT NULL DEFAULT 0,
    scanned BIGINT NOT NULL DEFAULT 0,
    copied BIGINT NOT NULL DEFAULT 0,
    repaired BIGINT NOT NULL DEFAULT 0,
    conflict_id BIGINT,
    last_complete BIGINT NOT NULL DEFAULT 0,
    started_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    elapsed_ms BIGINT NOT NULL DEFAULT 0
);
COMMENT ON TABLE behavior_sync_checkpoint IS '行为读仓唯一来源、扫描进度与写者租约';
COMMENT ON COLUMN behavior_sync_checkpoint.singleton IS '仅允许一个目标绑定';
COMMENT ON COLUMN behavior_sync_checkpoint.source_id IS '逻辑来源，默认按本库或指定库区分';
COMMENT ON COLUMN behavior_sync_checkpoint.source_fingerprint IS '物理来源摘要，变更需另行核对';
COMMENT ON COLUMN behavior_sync_checkpoint.epoch IS '从头核对的轮次';
COMMENT ON COLUMN behavior_sync_checkpoint.upper_id IS '轮开始时已提交的最大行为编号';
COMMENT ON COLUMN behavior_sync_checkpoint.cursor_id IS '本轮已提交页末编号';
COMMENT ON COLUMN behavior_sync_checkpoint.previous_high IS '开轮时目标最大编号，仅用于补入统计';
COMMENT ON COLUMN behavior_sync_checkpoint.run_id IS '本轮运行号，接管时保持';
COMMENT ON COLUMN behavior_sync_checkpoint.owner IS '本次执行唯一标识';
COMMENT ON COLUMN behavior_sync_checkpoint.lease_until IS '数据库时间的写者租约截止';
COMMENT ON COLUMN behavior_sync_checkpoint.attempt IS '本轮领取次数，含首次';
COMMENT ON COLUMN behavior_sync_checkpoint.state IS '运行、完成或内容冲突暂停';
COMMENT ON COLUMN behavior_sync_checkpoint.pages IS '已核对页数';
COMMENT ON COLUMN behavior_sync_checkpoint.scanned IS '本轮已核对行数';
COMMENT ON COLUMN behavior_sync_checkpoint.copied IS '本轮实际新增行数';
COMMENT ON COLUMN behavior_sync_checkpoint.repaired IS '低于原目标最大编号的新增行数';
COMMENT ON COLUMN behavior_sync_checkpoint.conflict_id IS '首个同编号异内容的源编号';
COMMENT ON COLUMN behavior_sync_checkpoint.last_complete IS '最近一个已完成的轮次，零表示尚未完成';
COMMENT ON COLUMN behavior_sync_checkpoint.started_at IS '本轮首次领取时间';
COMMENT ON COLUMN behavior_sync_checkpoint.elapsed_ms IS '本轮至最近一次进度提交的耗时，含续跑间隔';
