-- 只在选定的独立目录投影库上执行。读账号无权提交别名。
CREATE TABLE search_alias (
    scope text NOT NULL CHECK (scope ~ '^[a-zA-Z0-9_-]{1,48}$'),
    generation text NOT NULL CHECK (generation ~ '^[a-zA-Z0-9_-]{1,64}$'),
    item_id bigint NOT NULL CHECK (item_id > 0),
    locale text NOT NULL,
    kind text NOT NULL CHECK (kind IN ('title','translation','alias','pinyin','initials')),
    norm text NOT NULL CHECK (length(norm) BETWEEN 1 AND 128),
    source text NOT NULL,
    revision bigint NOT NULL CHECK (revision > 0),
    deleted boolean NOT NULL,
    PRIMARY KEY(scope,generation,item_id,kind,norm)
);
COMMENT ON TABLE search_alias IS '按授权范围和词典代隔离的检索别名投影';
COMMENT ON COLUMN search_alias.scope IS '获准的目录范围';
COMMENT ON COLUMN search_alias.generation IS '冻结词典代';
COMMENT ON COLUMN search_alias.item_id IS '关联内容编号';
COMMENT ON COLUMN search_alias.locale IS '原始别名语言';
COMMENT ON COLUMN search_alias.kind IS '标题、译名、别名、拼音或首字母';
COMMENT ON COLUMN search_alias.norm IS '全半角归一、移除分隔符的查询键';
COMMENT ON COLUMN search_alias.source IS '许可字典或权威目录引用';
COMMENT ON COLUMN search_alias.revision IS '别名级递增来源版本';
COMMENT ON COLUMN search_alias.deleted IS '删除标记，阻止旧事件恢复已删词';
CREATE INDEX search_alias_prefix ON search_alias(scope,generation,norm text_pattern_ops,item_id) WHERE NOT deleted;
