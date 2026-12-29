-- 仅在直读行为库的兼容模式显式迁移。首次快照和安装触发器需持锁，在维护窗口执行整个事务。
BEGIN;
LOCK TABLE user_behavior IN SHARE ROW EXCLUSIVE MODE;
CREATE SCHEMA feedback_v1;
COMMENT ON SCHEMA feedback_v1 IS '仅对已看集合取有效变化代，不提供用户偏好或转化语义';
CREATE TABLE feedback_v1.source (
    singleton boolean PRIMARY KEY DEFAULT true CHECK(singleton),
    epoch uuid NOT NULL DEFAULT gen_random_uuid()
);
COMMENT ON TABLE feedback_v1.source IS '反馈缓存来源，清空或显式恢复时切换纪元';
COMMENT ON COLUMN feedback_v1.source.singleton IS '单库唯一';
COMMENT ON COLUMN feedback_v1.source.epoch IS '重建后不能与旧代命中同一缓存';

CREATE TABLE feedback_v1.member (
    user_id bigint NOT NULL CHECK(user_id>0),
    item_id bigint NOT NULL CHECK(item_id>0),
    refs bigint NOT NULL CHECK(refs>0),
    PRIMARY KEY(user_id,item_id)
);
COMMENT ON TABLE feedback_v1.member IS '用户物品已看成员及仍存在的有效源记录数';
COMMENT ON COLUMN feedback_v1.member.user_id IS '兼容用户号';
COMMENT ON COLUMN feedback_v1.member.item_id IS '有效反馈物品';
COMMENT ON COLUMN feedback_v1.member.refs IS '当前有效源记录数';

CREATE TABLE feedback_v1.revision (
    user_id bigint PRIMARY KEY CHECK(user_id>0),
    generation bigint NOT NULL CHECK(generation>=1),
    members bigint NOT NULL CHECK(members>=0),
    changed_ms bigint NOT NULL
);
COMMENT ON TABLE feedback_v1.revision IS '每个用户的已看代，与行为接受原子提交';
COMMENT ON COLUMN feedback_v1.revision.user_id IS '兼容用户号';
COMMENT ON COLUMN feedback_v1.revision.generation IS '仅实际成员改变时递增';
COMMENT ON COLUMN feedback_v1.revision.members IS '截止本代的不同物品总数';
COMMENT ON COLUMN feedback_v1.revision.changed_ms IS '数据库毫秒时间，用于活跃度和采纳时延';

INSERT INTO feedback_v1.source(singleton) VALUES(true);
INSERT INTO feedback_v1.member(user_id,item_id,refs)
SELECT user_id,item_id,count(*) FROM user_behavior
WHERE user_id>0 AND item_id>0 AND action IN ('CLICK','LIKE','PLAY','RATING') GROUP BY user_id,item_id;
INSERT INTO feedback_v1.revision(user_id,generation,members,changed_ms)
SELECT user_id,1,count(*),floor(extract(epoch FROM clock_timestamp())*1000)::bigint
FROM feedback_v1.member GROUP BY user_id;

CREATE FUNCTION feedback_v1.advance(uid bigint,iid bigint,delta int) RETURNS void LANGUAGE plpgsql AS $$
DECLARE n bigint;
BEGIN
    IF delta=1 THEN
        INSERT INTO feedback_v1.member(user_id,item_id,refs) VALUES(uid,iid,1)
        ON CONFLICT(user_id,item_id) DO UPDATE SET refs=feedback_v1.member.refs+1 RETURNING refs INTO n;
        IF n>1 THEN RETURN; END IF;
    ELSE
        SELECT refs INTO STRICT n FROM feedback_v1.member WHERE user_id=uid AND item_id=iid FOR UPDATE;
        IF n>1 THEN
            UPDATE feedback_v1.member SET refs=refs-1 WHERE user_id=uid AND item_id=iid;
            RETURN;
        END IF;
        DELETE FROM feedback_v1.member WHERE user_id=uid AND item_id=iid;
    END IF;
    INSERT INTO feedback_v1.revision(user_id,generation,members,changed_ms)
    VALUES(uid,1,1,floor(extract(epoch FROM clock_timestamp())*1000)::bigint)
    ON CONFLICT(user_id) DO UPDATE SET generation=feedback_v1.revision.generation+1,
        members=feedback_v1.revision.members+delta,changed_ms=excluded.changed_ms;
END $$;

CREATE FUNCTION feedback_v1.observe() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE removing boolean:=false; adding boolean:=false;
BEGIN
    IF TG_OP<>'INSERT' THEN
        removing:=OLD.user_id>0 AND OLD.item_id>0 AND OLD.action IN ('CLICK','LIKE','PLAY','RATING');
    END IF;
    IF TG_OP<>'DELETE' THEN
        adding:=NEW.user_id>0 AND NEW.item_id>0 AND NEW.action IN ('CLICK','LIKE','PLAY','RATING');
    END IF;
    IF removing AND adding AND OLD.user_id=NEW.user_id AND OLD.item_id=NEW.item_id THEN RETURN NULL; END IF;
    IF removing THEN PERFORM feedback_v1.advance(OLD.user_id,OLD.item_id,-1); END IF;
    IF adding THEN PERFORM feedback_v1.advance(NEW.user_id,NEW.item_id,1); END IF;
    RETURN NULL;
END $$;
CREATE TRIGGER seen_change AFTER INSERT OR UPDATE OF user_id,item_id,action OR DELETE ON user_behavior
    FOR EACH ROW EXECUTE FUNCTION feedback_v1.observe();

CREATE FUNCTION feedback_v1.reset() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    TRUNCATE feedback_v1.member,feedback_v1.revision;
    UPDATE feedback_v1.source SET epoch=gen_random_uuid();
    RETURN NULL;
END $$;
CREATE TRIGGER seen_reset AFTER TRUNCATE ON user_behavior FOR EACH STATEMENT EXECUTE FUNCTION feedback_v1.reset();
COMMIT;
