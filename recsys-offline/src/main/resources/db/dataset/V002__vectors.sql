-- 仅在独立训练库执行。每个隔离库装载一个向量版本，切换时保留旧库。
CREATE EXTENSION IF NOT EXISTS vector;
CREATE TABLE training_v1.vector_release (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    version text UNIQUE NOT NULL CHECK (version ~ '^[0-9a-f]{64}$'),
    dataset_id text NOT NULL REFERENCES training_v1.dataset_batch,
    scope text NOT NULL,
    cutoff_seconds bigint NOT NULL CHECK (cutoff_seconds > 0),
    published_at timestamptz
);
COMMENT ON TABLE training_v1.vector_release IS '独立索引库的唯一版本，禁止不同空间混写';
COMMENT ON COLUMN training_v1.vector_release.singleton IS '单例约束，库内仅一个版本';
COMMENT ON COLUMN training_v1.vector_release.version IS '输入、模型、词表、处理算法、范围和截点的组合摘要';
COMMENT ON COLUMN training_v1.vector_release.dataset_id IS '已发布训练集编号';
COMMENT ON COLUMN training_v1.vector_release.scope IS '隔离使用范围';
COMMENT ON COLUMN training_v1.vector_release.cutoff_seconds IS '用户画像包含的最后一秒';
COMMENT ON COLUMN training_v1.vector_release.published_at IS '全部校验后可见时间，空为构建中';

CREATE TABLE training_v1.item_vector_v2 (
    version text NOT NULL REFERENCES training_v1.vector_release(version),
    item_id bigint NOT NULL CHECK (item_id>0),
    embedding vector(768) NOT NULL CHECK (vector_norm(embedding)>0),
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY(version,item_id)
);
COMMENT ON TABLE training_v1.item_vector_v2 IS '独立版本内的影片标题和类别向量';
COMMENT ON COLUMN training_v1.item_vector_v2.version IS '向量版本摘要';
COMMENT ON COLUMN training_v1.item_vector_v2.item_id IS '训练集影片号';
COMMENT ON COLUMN training_v1.item_vector_v2.embedding IS '本地模型归一化输出';
COMMENT ON COLUMN training_v1.item_vector_v2.created_at IS '成功写入时间';
CREATE INDEX item_vector_v2_cos ON training_v1.item_vector_v2 USING hnsw (embedding vector_cosine_ops);

CREATE TABLE training_v1.user_vector_v2 (
    version text NOT NULL REFERENCES training_v1.vector_release(version),
    user_id bigint NOT NULL CHECK (user_id>0),
    embedding vector(768) NOT NULL CHECK (vector_norm(embedding)>0),
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY(version,user_id)
);
COMMENT ON TABLE training_v1.user_vector_v2 IS '有效评分物品均值归一化后的用户画像';
COMMENT ON COLUMN training_v1.user_vector_v2.version IS '向量版本摘要';
COMMENT ON COLUMN training_v1.user_vector_v2.user_id IS '训练集用户号';
COMMENT ON COLUMN training_v1.user_vector_v2.embedding IS '与物品同空间的用户向量';
COMMENT ON COLUMN training_v1.user_vector_v2.created_at IS '成功写入时间';
