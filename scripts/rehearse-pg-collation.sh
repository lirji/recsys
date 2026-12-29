#!/usr/bin/env bash
# 仅用于本地 recsys 单角色备份。归档及角色 SQL 必须来自已核实的专用实例。
# 仅创建随机新卷和隔离容器，不接入应用网络，不修改源实例。输出供人工对账。
set -euo pipefail
umask 077
dir=${1:?请指定受信的备份目录}
image=recsys-pg16:16.16-vector0.8.6
root=$(cd "$(dirname "$0")" && pwd)
docker image inspect "$image" >/dev/null
(
  cd "$dir"
  for file in roles.sql recsys.dump recsys_ds1.dump spicedb.dump; do
    test -s "$file"
    grep -Fx "$(shasum -a 256 "$file")" SHA256SUMS >/dev/null
  done
  test "$(grep -c '^CREATE ROLE ' roles.sql)" -eq 1
  grep -qx 'CREATE ROLE recsys;' roles.sql
)
dest=recsys-pg16-trial-$(openssl rand -hex 8)
vol=$(docker volume create --label recsys.migration="$dest")
echo "container=$dest volume=$vol"
# 临时密码仅用于初始化，随后还原原有角色。禁止在 shell 历史和日志中打印。
docker run --name "$dest" --network none --memory 1g -d \
  -v "$vol:/var/lib/postgresql/data" -e POSTGRES_DB=postgres -e POSTGRES_USER=recsys \
  -e POSTGRES_INITDB_ARGS='--locale=en_US.utf8 --encoding=UTF8' \
  --env-file <(printf 'POSTGRES_PASSWORD=%s\n' "$(openssl rand -hex 24)") \
  "$image" postgres -c max_connections=500 >/dev/null
for n in {1..30}; do
  if docker exec "$dest" pg_isready -h 127.0.0.1 -U recsys -d postgres >/dev/null; then break; fi
  sleep 1
done
docker exec "$dest" pg_isready -h 127.0.0.1 -U recsys -d postgres >/dev/null
grep '^ALTER ROLE recsys ' "$dir/roles.sql" |
  docker exec -i "$dest" psql -X -v ON_ERROR_STOP=1 -U recsys -d postgres 2>/dev/null
for db in recsys recsys_ds1 spicedb; do
  docker exec -i "$dest" pg_restore -U recsys --create --exit-on-error --dbname=postgres <"$dir/$db.dump"
  docker exec "$dest" vacuumdb -U recsys -d "$db" --analyze-only
done
# 原初始化脚本显式授权库主。逻辑导出会省略与默认等价的 ACL。
docker exec "$dest" psql -X -v ON_ERROR_STOP=1 -U recsys -d postgres \
  -c 'GRANT ALL PRIVILEGES ON DATABASE spicedb TO recsys'
"$root/check-pg-collation.sh" "$dest"
for db in recsys recsys_ds1; do
  docker exec -i "$dest" psql -X -v ON_ERROR_STOP=1 -U recsys -d "$db" <"$root/verify-pg-order.sql"
done
