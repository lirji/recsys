-- 每个派生库仅允许一个完整的四路召回包。大表先按页写入，最终一步同时发布。
CREATE TABLE training_v1.recall_release (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    bundle text UNIQUE NOT NULL CHECK (bundle ~ '^[0-9a-f]{64}$'),
    dataset_id text NOT NULL REFERENCES training_v1.dataset_batch,
    scope text NOT NULL CHECK (scope ~ '^[a-zA-Z0-9_-]{1,48}$'),
    r9_version text NOT NULL CHECK (length(r9_version) BETWEEN 1 AND 128),
    published_at timestamptz
);
COMMENT ON TABLE training_v1.recall_release IS '召回模型和检索数据的唯一成组版本';
COMMENT ON COLUMN training_v1.recall_release.singleton IS '独占物理库约束';
COMMENT ON COLUMN training_v1.recall_release.bundle IS '外部配置确认的召回包清单摘要';
COMMENT ON COLUMN training_v1.recall_release.dataset_id IS '发布的目录与样本版本';
COMMENT ON COLUMN training_v1.recall_release.scope IS '允许使用的隔离范围';
COMMENT ON COLUMN training_v1.recall_release.r9_version IS 'MIND 与 LightGCN 训练版本';
COMMENT ON COLUMN training_v1.recall_release.published_at IS '校验完成且可读取的时间，暂存期为空';

CREATE TABLE training_v1.recall_tower (
    bundle text NOT NULL REFERENCES training_v1.recall_release(bundle),
    item_id bigint NOT NULL CHECK (item_id > 0),
    embedding vector(64) NOT NULL CHECK (vector_norm(embedding) BETWEEN 0.9 AND 1.1),
    PRIMARY KEY(bundle, item_id)
);
COMMENT ON TABLE training_v1.recall_tower IS '双塔召回派生向量';
COMMENT ON COLUMN training_v1.recall_tower.bundle IS '召回包清单摘要';
COMMENT ON COLUMN training_v1.recall_tower.item_id IS '物品编号';
COMMENT ON COLUMN training_v1.recall_tower.embedding IS '对应模型输出的 64 维单位向量';

CREATE TABLE training_v1.recall_mind (
    bundle text NOT NULL REFERENCES training_v1.recall_release(bundle),
    item_id bigint NOT NULL CHECK (item_id > 0),
    embedding vector(64) NOT NULL CHECK (vector_norm(embedding) BETWEEN 0.9 AND 1.1),
    PRIMARY KEY(bundle, item_id)
);
COMMENT ON TABLE training_v1.recall_mind IS '多兴趣召回派生向量';
COMMENT ON COLUMN training_v1.recall_mind.bundle IS '召回包清单摘要';
COMMENT ON COLUMN training_v1.recall_mind.item_id IS '物品编号';
COMMENT ON COLUMN training_v1.recall_mind.embedding IS '对应模型输出的 64 维单位向量';

CREATE TABLE training_v1.recall_graph_item (
    bundle text NOT NULL REFERENCES training_v1.recall_release(bundle),
    item_id bigint NOT NULL CHECK (item_id > 0),
    embedding vector(64) NOT NULL CHECK (vector_norm(embedding) BETWEEN 0.9 AND 1.1),
    PRIMARY KEY(bundle, item_id)
);
COMMENT ON TABLE training_v1.recall_graph_item IS '图物品召回派生向量';
COMMENT ON COLUMN training_v1.recall_graph_item.bundle IS '召回包清单摘要';
COMMENT ON COLUMN training_v1.recall_graph_item.item_id IS '物品编号';
COMMENT ON COLUMN training_v1.recall_graph_item.embedding IS '对应模型输出的 64 维单位向量';

CREATE TABLE training_v1.recall_graph_user (
    bundle text NOT NULL REFERENCES training_v1.recall_release(bundle),
    user_id bigint NOT NULL CHECK (user_id > 0),
    embedding vector(64) NOT NULL CHECK (vector_norm(embedding) BETWEEN 0.9 AND 1.1),
    PRIMARY KEY(bundle, user_id)
);
COMMENT ON TABLE training_v1.recall_graph_user IS '图用户召回派生向量';
COMMENT ON COLUMN training_v1.recall_graph_user.bundle IS '召回包清单摘要';
COMMENT ON COLUMN training_v1.recall_graph_user.user_id IS '用户编号';
COMMENT ON COLUMN training_v1.recall_graph_user.embedding IS '对应模型输出的 64 维单位向量';

CREATE TABLE training_v1.recall_code (
    bundle text NOT NULL REFERENCES training_v1.recall_release(bundle),
    item_id bigint NOT NULL CHECK (item_id > 0),
    c0 int NOT NULL CHECK (c0 >= 0),
    c1 int NOT NULL CHECK (c1 >= 0),
    c2 int NOT NULL CHECK (c2 >= 0),
    PRIMARY KEY(bundle, item_id)
);
COMMENT ON TABLE training_v1.recall_code IS 'TIGER 三级语义码与逆向索引';
COMMENT ON COLUMN training_v1.recall_code.bundle IS '召回包清单摘要';
COMMENT ON COLUMN training_v1.recall_code.item_id IS '物品编号';
COMMENT ON COLUMN training_v1.recall_code.c0 IS '一级码';
COMMENT ON COLUMN training_v1.recall_code.c1 IS '二级码';
COMMENT ON COLUMN training_v1.recall_code.c2 IS '三级码';
CREATE INDEX recall_code_prefix ON training_v1.recall_code(bundle,c0,c1,c2,item_id);
