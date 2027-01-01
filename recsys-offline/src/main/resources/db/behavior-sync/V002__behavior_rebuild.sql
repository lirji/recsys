CREATE TABLE IF NOT EXISTS behavior_rebuild (
    run_id uuid PRIMARY KEY,
    source_id text NOT NULL,
    fingerprint text NOT NULL,
    snapshot_id text NOT NULL,
    upper_id bigint NOT NULL,
    previous_epoch bigint NOT NULL,
    old_summary text NOT NULL,
    new_summary text NOT NULL,
    watermarks text NOT NULL,
    published_at timestamptz
);
COMMENT ON TABLE behavior_rebuild IS '行为重建快照与原子发布账，未发布运行不可用于恢复';
COMMENT ON COLUMN behavior_rebuild.run_id IS '同步检查点的唯一运行号';
COMMENT ON COLUMN behavior_rebuild.source_id IS '原逻辑来源';
COMMENT ON COLUMN behavior_rebuild.fingerprint IS '原物理来源摘要';
COMMENT ON COLUMN behavior_rebuild.snapshot_id IS '源只读事务的可见事务快照';
COMMENT ON COLUMN behavior_rebuild.upper_id IS '快照内最大行为号';
COMMENT ON COLUMN behavior_rebuild.previous_epoch IS '构建前最后完整轮次';
COMMENT ON COLUMN behavior_rebuild.old_summary IS '旧读本摘要与分布';
COMMENT ON COLUMN behavior_rebuild.new_summary IS '源快照摘要与分布';
COMMENT ON COLUMN behavior_rebuild.watermarks IS '按范围的特征修订与删除水位，未接入单独标识';
COMMENT ON COLUMN behavior_rebuild.published_at IS '事务切换时间，未切换为空';

CREATE TABLE IF NOT EXISTS behavior_rebuild_row (
    run_id uuid NOT NULL REFERENCES behavior_rebuild(run_id),
    previous boolean NOT NULL,
    LIKE behavior_log INCLUDING COMMENTS,
    PRIMARY KEY (run_id,previous,id)
);
COMMENT ON TABLE behavior_rebuild_row IS '行为重建暂存与旧读本，仅授权离线执行器读写，归档前核对下游及删除要求';
COMMENT ON COLUMN behavior_rebuild_row.run_id IS '所属重建运行号';
COMMENT ON COLUMN behavior_rebuild_row.previous IS '真为切换前备份，假为源快照暂存';
