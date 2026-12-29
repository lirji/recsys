-- 仅在独立训练库中由迁移账号执行。每个环境使用独立库，应用无建表权限。
CREATE SCHEMA training_v1;
COMMENT ON SCHEMA training_v1 IS '隔离的 MovieLens small 训练数据版本';

CREATE TABLE training_v1.dataset_batch (
    dataset_id text PRIMARY KEY CHECK (dataset_id ~ '^[a-f0-9]{64}$'),
    source_kind text NOT NULL DEFAULT 'MOVIELENS_SMALL' CHECK (source_kind='MOVIELENS_SMALL'),
    schema_version integer NOT NULL DEFAULT 1 CHECK (schema_version=1),
    cutoff_seconds bigint NOT NULL CHECK (cutoff_seconds > 0),
    movie_count integer NOT NULL CHECK (movie_count BETWEEN 1 AND 100000),
    rating_count integer NOT NULL CHECK (rating_count BETWEEN 1 AND 1000000),
    committed integer NOT NULL DEFAULT 0 CHECK (committed BETWEEN 0 AND movie_count + rating_count),
    state text NOT NULL DEFAULT 'STAGING' CHECK (state IN ('STAGING','PUBLISHED')),
    published_at timestamptz,
    CHECK ((state='PUBLISHED') = (published_at IS NOT NULL)),
    CHECK (state='STAGING' OR committed=movie_count + rating_count)
);
COMMENT ON TABLE training_v1.dataset_batch IS '训练版本与可恢复导入进度';
COMMENT ON COLUMN training_v1.dataset_batch.dataset_id IS '来源版本、截点及文件摘要组成的 SHA256';
COMMENT ON COLUMN training_v1.dataset_batch.source_kind IS '受控来源类型';
COMMENT ON COLUMN training_v1.dataset_batch.schema_version IS '预检解析版本';
COMMENT ON COLUMN training_v1.dataset_batch.cutoff_seconds IS '包含在内的最晚 Unix 秒';
COMMENT ON COLUMN training_v1.dataset_batch.movie_count IS '预检影片数';
COMMENT ON COLUMN training_v1.dataset_batch.rating_count IS '预检评分数';
COMMENT ON COLUMN training_v1.dataset_batch.committed IS '先影片后评分的连续已提交行数';
COMMENT ON COLUMN training_v1.dataset_batch.state IS '暂存或已发布';
COMMENT ON COLUMN training_v1.dataset_batch.published_at IS '首次发布时刻';

CREATE TABLE training_v1.movie (
    dataset_id text NOT NULL REFERENCES training_v1.dataset_batch,
    row_no integer NOT NULL CHECK (row_no > 0),
    item_id bigint NOT NULL CHECK (item_id > 0),
    title text NOT NULL,
    genres text NOT NULL,
    PRIMARY KEY(dataset_id,row_no), UNIQUE(dataset_id,item_id)
);
COMMENT ON TABLE training_v1.movie IS '版本内影片元数据';
COMMENT ON COLUMN training_v1.movie.dataset_id IS '不可变输入版本';
COMMENT ON COLUMN training_v1.movie.row_no IS '文件数据行序号，从一开始';
COMMENT ON COLUMN training_v1.movie.item_id IS '来源影片号';
COMMENT ON COLUMN training_v1.movie.title IS '来源标题';
COMMENT ON COLUMN training_v1.movie.genres IS '来源类型列表';

CREATE TABLE training_v1.rating (
    dataset_id text NOT NULL,
    row_no integer NOT NULL CHECK (row_no > 0),
    user_id bigint NOT NULL CHECK (user_id > 0),
    item_id bigint NOT NULL,
    half_stars smallint NOT NULL CHECK (half_stars BETWEEN 1 AND 10),
    event_seconds bigint NOT NULL CHECK (event_seconds > 0),
    PRIMARY KEY(dataset_id,row_no), UNIQUE(dataset_id,user_id,item_id),
    FOREIGN KEY(dataset_id,item_id) REFERENCES training_v1.movie(dataset_id,item_id)
);
COMMENT ON TABLE training_v1.rating IS '版本内显式评分，不含点击推断';
COMMENT ON COLUMN training_v1.rating.dataset_id IS '不可变输入版本';
COMMENT ON COLUMN training_v1.rating.row_no IS '评分文件数据行序号，从一开始';
COMMENT ON COLUMN training_v1.rating.user_id IS '来源用户号';
COMMENT ON COLUMN training_v1.rating.item_id IS '同一版本影片号';
COMMENT ON COLUMN training_v1.rating.half_stars IS '半星数，除二得到评分';
COMMENT ON COLUMN training_v1.rating.event_seconds IS '评分发生的 Unix 秒';

CREATE VIEW training_v1.published_movie AS
SELECT m.* FROM training_v1.movie m JOIN training_v1.dataset_batch b USING(dataset_id)
WHERE b.state='PUBLISHED' AND m.row_no <= b.movie_count;
CREATE VIEW training_v1.published_rating AS
SELECT r.dataset_id,r.row_no,r.user_id,r.item_id,r.half_stars / 2.0 AS rating,r.event_seconds
FROM training_v1.rating r JOIN training_v1.dataset_batch b USING(dataset_id)
WHERE b.state='PUBLISHED' AND r.row_no <= b.rating_count;
