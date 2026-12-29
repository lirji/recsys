#!/usr/bin/env bash
# 仅在已核验的本机 dev-infra 主库上执行一次。碰到同名对象或角色时整笔回滚。
set -euo pipefail
: "${RECSYS_EXPECTED_PG_VOLUME:?请指定已核准的本机数据卷}"
: "${RECSYS_EXPECTED_PG_SYSTEM_ID:?请指定本机数据库系统标识}"
[[ "$RECSYS_EXPECTED_PG_SYSTEM_ID" =~ ^[0-9]+$ ]]
cd "$(dirname "$0")/.."
sql=recsys-console/src/main/resources/db/experience/V001__experience.sql
[[ $(shasum -a 256 "$sql" | awk '{print $1}') == 18c081dc1ff60d75d94ca3c351d72609964280c5c95872d2f9d6f641f902acf2 ]]
[[ ${DOCKER_HOST:-$(docker context inspect --format '{{.Endpoints.docker.Host}}')} == unix://* ]]
container=$(docker inspect -f '{{.Id}}' dev-infra-recsys-postgres-1)
[[ $(docker inspect -f '{{index .Config.Labels "com.docker.compose.service"}} {{range .Mounts}}{{if eq .Destination "/var/lib/postgresql/data"}}{{.Name}}{{end}}{{end}}' "$container") == "recsys-postgres $RECSYS_EXPECTED_PG_VOLUME" ]]
{
cat <<'SQL'
BEGIN;
SET LOCAL lock_timeout='3s';
SET LOCAL statement_timeout='10s';
SET LOCAL search_path=public,pg_catalog;
SELECT current_database()='recsys' AND NOT pg_is_in_recovery()
 AND system_identifier::text=:'expected' AS verified FROM pg_control_system() \gset
\if :verified
\else
  DO $$BEGIN RAISE EXCEPTION '数据库标识不符'; END$$;
\endif
CREATE ROLE recsys_experience_approval NOLOGIN;
CREATE ROLE recsys_experience_runtime NOLOGIN;
SQL
cat "$sql"
cat <<'SQL'
REVOKE ALL ON experience_policy,experience_minute FROM PUBLIC;
GRANT SELECT,INSERT,UPDATE ON experience_policy TO recsys_experience_approval;
GRANT SELECT,UPDATE(lock_epoch) ON experience_policy TO recsys_experience_runtime;
GRANT SELECT,INSERT,UPDATE(samples,expires_at),DELETE ON experience_minute TO recsys_experience_runtime;
SET LOCAL ROLE recsys_experience_runtime;
SELECT count(*) AS active FROM experience_policy WHERE state='ACTIVE';
SELECT version FROM experience_policy FOR UPDATE;
SELECT count(*) AS buckets FROM experience_minute;
DO $$BEGIN
 IF has_column_privilege('experience_policy','state','UPDATE')
    OR has_table_privilege('experience_policy','INSERT') THEN
    RAISE EXCEPTION '运行角色不应拥有审批权';
 END IF;
END$$;
COMMIT;
SQL
} | docker exec -i "$container" psql -X -v ON_ERROR_STOP=1 -v expected="$RECSYS_EXPECTED_PG_SYSTEM_ID" -U recsys -d recsys
