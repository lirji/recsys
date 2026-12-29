CREATE TABLE personal_delivery_v1.search_attempt (
    delivery_id uuid PRIMARY KEY REFERENCES personal_delivery_v1.delivery(delivery_id),
    lexical text NOT NULL CHECK (lexical IN ('OK','REJECTED','FAILED','TIMEOUT','OFF','INTERRUPTED')),
    semantic text NOT NULL CHECK (semantic IN ('OK','REJECTED','FAILED','TIMEOUT','OFF','INTERRUPTED')),
    image text NOT NULL CHECK (image IN ('OK','REJECTED','FAILED','TIMEOUT','OFF','INTERRUPTED')),
    rerank text NOT NULL CHECK (rerank IN ('OK','REJECTED','FAILED','TIMEOUT','OFF','INTERRUPTED')),
    dictionary_revision bigint,
    dictionary_digest text,
    vector_version text,
    image_version text,
    model_version text,
    CHECK ((lexical='OK')=(dictionary_revision IS NOT NULL) AND (lexical='OK')=(dictionary_digest IS NOT NULL)),
    CHECK ((semantic='OK')=(vector_version IS NOT NULL) AND (image='OK')=(image_version IS NOT NULL) AND (rerank='OK')=(model_version IS NOT NULL)),
    CHECK (lexical='OK' OR semantic='OK' OR image='OK')
);
COMMENT ON TABLE personal_delivery_v1.search_attempt IS '个人检索实际执行路径，不持久化查询原文、图片或备选物品';
COMMENT ON COLUMN personal_delivery_v1.search_attempt.delivery_id IS '所属搜索交付';
COMMENT ON COLUMN personal_delivery_v1.search_attempt.lexical IS '词法实际结果';
COMMENT ON COLUMN personal_delivery_v1.search_attempt.semantic IS '本地语义实际结果';
COMMENT ON COLUMN personal_delivery_v1.search_attempt.image IS '本地图片实际结果';
COMMENT ON COLUMN personal_delivery_v1.search_attempt.rerank IS '头部精排实际结果';
COMMENT ON COLUMN personal_delivery_v1.search_attempt.dictionary_revision IS '实际使用词典的连续水位';
COMMENT ON COLUMN personal_delivery_v1.search_attempt.dictionary_digest IS '实际使用的词典批次摘要';
COMMENT ON COLUMN personal_delivery_v1.search_attempt.vector_version IS '语义向量空间版本';
COMMENT ON COLUMN personal_delivery_v1.search_attempt.image_version IS '合成图片索引版本';
COMMENT ON COLUMN personal_delivery_v1.search_attempt.model_version IS '精排清单摘要';

CREATE TABLE personal_delivery_v1.search_rank (
    scope text NOT NULL,
    delivery_id uuid NOT NULL REFERENCES personal_delivery_v1.search_attempt(delivery_id),
    item_id bigint NOT NULL,
    lexical_rank integer NOT NULL CHECK(lexical_rank BETWEEN 0 AND 128),
    semantic_rank integer NOT NULL CHECK(semantic_rank BETWEEN 0 AND 128),
    visual_rank integer NOT NULL CHECK(visual_rank BETWEEN 0 AND 128),
    rrf double precision NOT NULL CHECK(rrf>0 AND rrf<=1.5),
    PRIMARY KEY(scope,delivery_id,item_id),
    FOREIGN KEY(scope,delivery_id,item_id) REFERENCES personal_delivery_v1.delivery_snapshot(scope,delivery_id,item_id),
    CHECK(lexical_rank+semantic_rank+visual_rank>0)
);
COMMENT ON TABLE personal_delivery_v1.search_rank IS '仅保留已签发槽位的融合前各路次序与融合分数';
COMMENT ON COLUMN personal_delivery_v1.search_rank.scope IS '部署隔离范围';
COMMENT ON COLUMN personal_delivery_v1.search_rank.delivery_id IS '检索路径';
COMMENT ON COLUMN personal_delivery_v1.search_rank.item_id IS '实际交付物品号';
COMMENT ON COLUMN personal_delivery_v1.search_rank.lexical_rank IS '词法名次，零表示未召回';
COMMENT ON COLUMN personal_delivery_v1.search_rank.semantic_rank IS '语义名次，零表示未召回';
COMMENT ON COLUMN personal_delivery_v1.search_rank.visual_rank IS '图像名次，零表示未召回';
COMMENT ON COLUMN personal_delivery_v1.search_rank.rrf IS '重排前加权倒数排名融合分数';
