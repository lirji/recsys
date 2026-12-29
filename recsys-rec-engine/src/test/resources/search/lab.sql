-- 仅供新建的独立 MovieLens 演练库。既有 schema 一律拒绝复用。
CREATE SCHEMA search_lab;
COMMENT ON SCHEMA search_lab IS '独立中文检索与现有英文全文检索对照';
SET search_path=search_lab,public;
CREATE TABLE search_lab.item (
    item_id bigint PRIMARY KEY,
    title text NOT NULL,
    category text NOT NULL,
    title_tsv tsvector GENERATED ALWAYS AS (to_tsvector('english', title)) STORED
);
COMMENT ON TABLE search_lab.item IS '只用于已冻结 MovieLens 快照的检索实验';
COMMENT ON COLUMN search_lab.item.item_id IS '本地电影标识';
COMMENT ON COLUMN search_lab.item.title IS '英文原名';
COMMENT ON COLUMN search_lab.item.category IS '来源分类';
COMMENT ON COLUMN search_lab.item.title_tsv IS '原英文全文检索向量';
INSERT INTO search_lab.item(item_id,title,category)
    SELECT item_id,title,genres FROM training_v1.published_movie
     WHERE dataset_id='30475b0983e793953d9cc179b3d1898509f5d43bea59a42acb01e19963810bf8';
CREATE INDEX item_terms ON search_lab.item USING gin(title_tsv);
