-- 只装入一次性 PostgreSQL，模拟已有主库的最小结构。
CREATE TABLE item(item_id bigint primary key,title text,category text,tags text[],description text,popularity float default 0);
CREATE TABLE item_embedding(item_id bigint primary key,embedding text,model text);
CREATE TABLE app_user(user_id bigint primary key,profile jsonb,updated_at timestamp default now());
CREATE TABLE user_behavior(user_id bigint,action text default 'click',ts timestamp default timestamp '2026-12-31',item_id bigint default 101,scene text default 'home',position int,value float,bucket text);
CREATE TABLE user_embedding(user_id bigint);
INSERT INTO item VALUES (101,'星河探险','科幻',ARRAY['太空','冒险'],'远航记录'),(102,'春日来信','剧情',ARRAY['生活'],'日常随笔'),(103,'月球车','科幻',ARRAY['太空'],'月面之旅');
INSERT INTO app_user SELECT i,'{"categories":["科幻"]}',timestamp '2026-12-30' FROM generate_series(1,23) i;
INSERT INTO user_behavior VALUES(7);
