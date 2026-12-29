-- 仅在隔离恢复副本执行。amcheck 和临时查询设置均随事务回退。
BEGIN ISOLATION LEVEL REPEATABLE READ;
CREATE EXTENSION IF NOT EXISTS amcheck;
SELECT count(bt_index_parent_check(indexrelid,true,true)) FROM pg_index i JOIN pg_class t ON t.oid=i.indrelid WHERE t.relnamespace='public'::regnamespace AND 'pg_catalog."default"'::regcollation::oid=ANY(i.indcollation);
DO $check$
DECLARE r record; q text; plan json; a text; b text;
BEGIN
-- 对比同一快照中完整的键序列。强制核对具体索引，避免顺序扫描和显式排序掩盖错误。
FOR r IN
 SELECT i.indexrelid::regclass AS idx, i.indrelid::regclass AS tbl,
  coalesce(' WHERE '||pg_get_expr(i.indpred,i.indrelid),'') AS predicate,
  string_agg(pg_get_indexdef(i.indexrelid,k,true),', ' ORDER BY k) AS cols,
  string_agg(pg_get_indexdef(i.indexrelid,k,true)||case when (i.indoption[k-1]&1)=1 then ' DESC' else '' end,', ' ORDER BY k) AS ordering
 FROM pg_index i JOIN pg_class t ON t.oid=i.indrelid CROSS JOIN LATERAL generate_series(1,i.indnkeyatts) k
 WHERE t.relnamespace='public'::regnamespace AND 'pg_catalog."default"'::regcollation::oid=ANY(i.indcollation)
 GROUP BY i.indexrelid,i.indrelid,i.indpred::text,pg_get_expr(i.indpred,i.indrelid)
LOOP
 q:=format('SELECT md5(string_agg(row_to_json(x)::text,'''')) FROM (SELECT %s FROM %s %s ORDER BY %s) x', r.cols,r.tbl,r.predicate,r.ordering);
 SET LOCAL enable_sort=on; SET LOCAL enable_seqscan=on; SET LOCAL enable_indexscan=off; SET LOCAL enable_indexonlyscan=off; SET LOCAL enable_bitmapscan=off;
 EXECUTE q INTO a;
 SET LOCAL enable_sort=off; SET LOCAL enable_seqscan=off; SET LOCAL enable_indexscan=on; SET LOCAL enable_indexonlyscan=on;
 EXECUTE 'EXPLAIN (format json) '||q INTO plan;
 IF position(r.idx::text IN plan::text)=0 THEN RAISE EXCEPTION 'wrong index %', r.idx; END IF;
 EXECUTE q INTO b;
 IF a IS DISTINCT FROM b THEN RAISE EXCEPTION 'order mismatch %',r.idx;END IF;
END LOOP;
END $check$;
ROLLBACK;
