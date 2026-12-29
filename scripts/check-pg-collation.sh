#!/usr/bin/env bash
# 只读检查专用 PostgreSQL 默认及具名排序版本。发现差异时返回 1，连接错误直接失败。
set -euo pipefail
container=${1:-dev-infra-recsys-postgres-1}
query() {
  docker exec -i -e 'PGOPTIONS=-c default_transaction_read_only=on -c statement_timeout=15000' "$container" \
    psql -XAtq -v ON_ERROR_STOP=1 -U "${PGUSER:-recsys}" -d "$1"
}
dbs=$(query postgres <<<"select datname from pg_database where datallowconn order by datname")
test -n "$dbs"
status=0
while IFS= read -r db; do
  # 默认排序的依赖不能仅通过 pg_depend 推断。索引计数仅用于圈定核查范围。
  report=$(query "$db" <<'SQL'
SELECT datname, datcollversion, pg_database_collation_actual_version(oid),
  (SELECT count(*) FROM pg_collation WHERE collversion IS NOT NULL
    AND collversion IS DISTINCT FROM pg_collation_actual_version(oid)),
  (SELECT count(*) FROM pg_index i JOIN pg_class t ON t.oid=i.indrelid
    WHERE t.relnamespace='public'::regnamespace
    AND 'pg_catalog."default"'::regcollation::oid=ANY(i.indcollation))
FROM pg_database WHERE datname=current_database();
SQL
)
  IFS='|' read -r name recorded actual named indexes <<<"$report"
  printf '%s recorded=%s actual=%s named_mismatch=%s public_default_indexes=%s\n' "$name" "$recorded" "$actual" "$named" "$indexes"
  [[ "$name" == "$db" && "$recorded" == "$actual" && "$named" == 0 ]] || status=1
done <<<"$dbs"
exit "$status"
