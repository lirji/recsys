BEGIN;
SELECT behavior_verify_source_schema();
INSERT INTO behavior_event_schema_history(version,script_sha256)
VALUES(3,current_setting('recsys.migration_sha256'));

-- 只保存终态，发件箱保留不可变的源快照，源业务表仍可按原策略归档。
CREATE TABLE behavior_client_receipt (
    scope VARCHAR(128) NOT NULL CHECK (btrim(scope) <> ''),
    producer VARCHAR(200) NOT NULL CHECK (btrim(producer) <> ''),
    client_event_id VARCHAR(128) NOT NULL CHECK (btrim(client_event_id) <> ''),
    intent_sha256 CHAR(64) NOT NULL CHECK (intent_sha256 ~ '^[0-9a-f]{64}$'),
    source_id UUID NOT NULL,
    behavior_id BIGINT NOT NULL,
    first_result VARCHAR(16) NOT NULL CHECK (first_result IN ('ACCEPTED','DUPLICATE')),
    accepted_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (scope,producer,client_event_id),
    FOREIGN KEY (source_id,behavior_id) REFERENCES behavior_event_outbox(source_id,behavior_id)
);
CREATE TRIGGER behavior_client_receipt_immutable BEFORE UPDATE OR DELETE ON behavior_client_receipt
FOR EACH ROW EXECUTE FUNCTION behavior_event_immutable();
COMMENT ON TABLE behavior_client_receipt IS '受控行为事件的不可变首次受理结果';
COMMENT ON COLUMN behavior_client_receipt.scope IS '可信身份授权的业务范围';
COMMENT ON COLUMN behavior_client_receipt.producer IS '可信调用主体';
COMMENT ON COLUMN behavior_client_receipt.client_event_id IS '调用方跨批次重试复用的原事件号';
COMMENT ON COLUMN behavior_client_receipt.intent_sha256 IS '原始业务意图摘要，不含服务端归因与接收时间';
COMMENT ON COLUMN behavior_client_receipt.source_id IS '行为源实例身份';
COMMENT ON COLUMN behavior_client_receipt.behavior_id IS '源行编号，与源身份共同关联可靠发件义务';
COMMENT ON COLUMN behavior_client_receipt.first_result IS '首次处理结果，已有曝光点击可复用原义务';
COMMENT ON COLUMN behavior_client_receipt.accepted_at IS '首次处理时间';
COMMIT;
