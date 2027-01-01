#!/usr/bin/env bash
# 仅使用本轮测试构建、随机端口和一次性容器。
set -euo pipefail
cd "$(dirname "$0")/.."
export E
E=$(mktemp -d "${TMPDIR:-/tmp}/recsys-quality.XXXXXXXX")
echo "Evidence $E"
mkdir "$E/shots"
cleanup() {
  if [[ -n "${vite:-}" ]]; then kill "$vite" 2>/dev/null || true; fi
  if [[ -n "${lab:-}" ]]; then touch "$E/done"; wait "$lab" || true; fi
}
trap cleanup EXIT
mvn -B "$@" -pl recsys-console -am test -Dtest=JobConsolePostgresTest -Dsurefire.failIfNoSpecifiedTests=false >"$E/database.log" 2>&1
cp=$(python3 - <<'PY'
import xml.etree.ElementTree as ET
suite=ET.parse('recsys-console/target/surefire-reports/TEST-com.recsys.console.jobs.JobConsolePostgresTest.xml')
assert all(suite.getroot().get(k)=='0' for k in ['skipped','errors','failures'])
print(suite.find('.//property[@name="java.class.path"]').get('value'))
PY
)
javac -parameters -proc:none -cp "$cp" -d "$E" scripts/console-quality/*.java
cd recsys-console
java -Dapi.version=1.40 -cp "$E:$cp" com.recsys.console.jobs.Lab "$E" >"$E/service.log" 2>&1 &
lab=$!
for _ in {1..100}; do
  [[ -s "$E/port" ]] && break
  kill -0 "$lab"
  sleep 1
done
port=$(cat "$E/port")
[[ "$port" =~ ^[1-9][0-9]{3,4}$ ]] && ((port <= 65535)) || exit 1
export RECSYS_GATEWAY="http://127.0.0.1:$port"
export VITE_CONSOLE_FEATURES=data-quality,job-runs,registry,incidents,incident-actions VITE_AUTH_MODE=legacy
export UI_PORT
UI_PORT=$(python3 -c "import socket; s=socket.socket(); s.bind(('127.0.0.1',0)); print(s.getsockname()[1])")
cd ../console
node_modules/.bin/vite --host 127.0.0.1 --port "$UI_PORT" --strictPort >"$E/vite.log" 2>&1 &
vite=$!
ready=false
for _ in {1..60}; do
  if curl --noproxy '*' -fsS "http://127.0.0.1:$UI_PORT/api/console/report/index" 2>/dev/null | grep -q 'data-quality-lab.csv'; then ready=true; break; fi
  kill -0 "$vite"
  sleep 1
done
kill -0 "$vite"
[[ "$ready" == true ]] || { echo "隔离报表探测失败" >&2; exit 1; }
node ../scripts/console-quality/flow.cjs
touch "$E/done"
wait "$lab"
lab=
grep '^CLAIM ' "$E/service.log"
