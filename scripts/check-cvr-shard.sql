-- 在 ds_0 / ds_1 各自的只读连接上运行。只核对当前 schema，绝不补列或重启初始化。
\set ON_ERROR_STOP on
BEGIN READ ONLY;
SELECT current_database() AS db, current_schema() AS schema_name,
       c.table_name, c.data_type, c.column_default, c.is_nullable,
       ARRAY(SELECT pg_get_constraintdef(pc.oid)
             FROM pg_constraint pc
             WHERE pc.conrelid=to_regclass(format('%I.%I', c.table_schema,c.table_name))
               AND pg_get_constraintdef(pc.oid) LIKE '%review_status%' ORDER BY 1) AS constraints
FROM information_schema.columns c
WHERE c.table_schema=current_schema() AND c.table_name IN ('ad','ad_creative')
  AND c.column_name='review_status'
ORDER BY c.table_name;

SELECT count(*)=2 AS cvr_ok
FROM information_schema.columns
WHERE table_schema=current_schema() AND table_name IN ('ad','ad_creative')
  AND column_name='review_status' AND data_type='text' AND is_nullable='YES'
  AND column_default='''approved''::text'
  AND NOT EXISTS (SELECT FROM pg_constraint pc
                  WHERE pc.conrelid=to_regclass(format('%I.%I', table_schema,table_name))
                    AND pg_get_constraintdef(pc.oid) LIKE '%review_status%') \gset
ROLLBACK;
\if :cvr_ok
\echo 'CVR review_status matches bootstrap contract'
\else
\echo 'CVR review_status mismatch. Stop rollout and request shard-owner review.'
DO $$ BEGIN RAISE EXCEPTION 'CVR shard contract mismatch'; END $$;
\endif
