-- 已批准的目录侧增量源。复用 v1 别名，未经过新流程的旧词条不自动进入联想。
CREATE SCHEMA search_v2;
COMMENT ON SCHEMA search_v2 IS '受权搜索词典与文档词频';
ALTER TABLE search_alias ADD COLUMN display_name text, ADD COLUMN suggest boolean NOT NULL DEFAULT false;
COMMENT ON COLUMN search_alias.display_name IS '来源审定的展示文字，禁止从输入反推';
COMMENT ON COLUMN search_alias.suggest IS '词条是否获准出现在联想中';
CREATE TABLE search_v2.dictionary (
    scope text NOT NULL CHECK(scope ~ '^[a-zA-Z0-9_-]{1,48}$'),
    generation text NOT NULL CHECK(generation ~ '^[a-zA-Z0-9_-]{1,64}$'),
    dataset text NOT NULL CHECK(dataset ~ '^[a-f0-9]{64}$'),
    approval text NOT NULL CHECK(length(approval) BETWEEN 1 AND 120),
    tokenizer text NOT NULL CHECK(tokenizer='title-grams-v1'),
    revision bigint NOT NULL DEFAULT 0 CHECK(revision>=0),
    digest text NOT NULL CHECK(digest ~ '^[a-f0-9]{64}$'),
    active boolean NOT NULL DEFAULT false,
    valid_until timestamptz NOT NULL,
    PRIMARY KEY(scope,generation)
);
COMMENT ON TABLE search_v2.dictionary IS '更新和读取使用的同一目录水位';
COMMENT ON COLUMN search_v2.dictionary.scope IS '部署范围';
COMMENT ON COLUMN search_v2.dictionary.generation IS '字典代';
COMMENT ON COLUMN search_v2.dictionary.dataset IS '授权语料摘要';
COMMENT ON COLUMN search_v2.dictionary.approval IS '发布批准引用';
COMMENT ON COLUMN search_v2.dictionary.tokenizer IS '查询和词典共用的归一化与切词版本';
COMMENT ON COLUMN search_v2.dictionary.revision IS '连续进度';
COMMENT ON COLUMN search_v2.dictionary.digest IS '最近成功批次的外部摘要';
COMMENT ON COLUMN search_v2.dictionary.active IS '是否允许读取';
COMMENT ON COLUMN search_v2.dictionary.valid_until IS '字典授权失效时间';

CREATE TABLE search_v2.document (
    scope text NOT NULL,
    generation text NOT NULL,
    item_id bigint NOT NULL CHECK(item_id>0),
    revision bigint NOT NULL CHECK(revision>0),
    deleted boolean NOT NULL,
    PRIMARY KEY(scope,generation,item_id),
    FOREIGN KEY(scope,generation) REFERENCES search_v2.dictionary(scope,generation)
);
COMMENT ON TABLE search_v2.document IS '单个内容所有同义词的更新和删除墓碑';
COMMENT ON COLUMN search_v2.document.scope IS '部署范围';
COMMENT ON COLUMN search_v2.document.generation IS '字典代';
COMMENT ON COLUMN search_v2.document.item_id IS '受权内容';
COMMENT ON COLUMN search_v2.document.revision IS '最近完整文档所在的批次';
COMMENT ON COLUMN search_v2.document.deleted IS '撤销后删除全部活动词和前缀';

CREATE TABLE search_v2.gram (
    scope text NOT NULL,
    generation text NOT NULL,
    item_id bigint NOT NULL,
    term text NOT NULL CHECK(length(term) BETWEEN 1 AND 3),
    PRIMARY KEY(scope,generation,item_id,term),
    FOREIGN KEY(scope,generation,item_id) REFERENCES search_v2.document(scope,generation,item_id)
);
COMMENT ON TABLE search_v2.gram IS '所有词条按物品去重的连续片段，可按版本计算逆文档频率';
COMMENT ON COLUMN search_v2.gram.scope IS '部署范围';
COMMENT ON COLUMN search_v2.gram.generation IS '字典代';
COMMENT ON COLUMN search_v2.gram.item_id IS '内容号';
COMMENT ON COLUMN search_v2.gram.term IS '按 Unicode 码点切出的片段';

CREATE INDEX gram_lookup ON search_v2.gram(scope,generation,term,item_id);
CREATE INDEX authorized_prefix ON search_alias(scope,generation,norm text_pattern_ops,item_id)
    WHERE NOT deleted AND suggest;
