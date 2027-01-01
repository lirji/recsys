#!/usr/bin/env bash
# 只允许一次性测试库和动态分配的回环端口。真实授权与网关协议由单独的测试覆盖。
set -euo pipefail
cd "$(dirname "$0")/.."
export E
E=$(mktemp -d "${TMPDIR:-/tmp}/recsys-business.XXXXXXXX")
echo "Evidence $E"
mkdir -p "$E/shots" "$E/mapper/user/primary"
cleanup(){
  if [[ -n "${vite:-}" ]]; then kill "$vite" 2>/dev/null || true; fi
  if [[ -n "${lab:-}" ]]; then kill "$lab" 2>/dev/null || true; wait "$lab" || true; fi
}
trap cleanup EXIT
mvn -B "$@" -pl recsys-console -am test -Dtest=BusinessPostgresTest -Dsurefire.failIfNoSpecifiedTests=false >"$E/database.log" 2>&1
cp recsys-user/src/main/resources/mapper/user/primary/UserProfileMapper.xml "$E/mapper/user/primary/"
R=recsys-rec-engine/src/main/java/com/recsys/recengine
U=recsys-user/src/main/java/com/recsys/user
# 在独立目录装配双宿主，避免向生产控制台添加引擎依赖。
classpath=$(python3 - <<'PY'
import xml.etree.ElementTree as ET
suite=ET.parse('recsys-console/target/surefire-reports/TEST-com.recsys.console.business.BusinessPostgresTest.xml')
assert suite.getroot().get('skipped')=='0'
print(suite.find('.//property[@name="java.class.path"]').get('value'))
PY
)
javac -parameters -proc:none -cp "$E:$classpath" -d "$E" "$U"/persistence/mapper/UserProfileMapper.java "$U"/UserProfileService.java \
 "$R"/user/{InProcessUserGateway,UserGateway}.java "$R"/{UserInterestController,InterestCommands,ConsoleUserPermissionsController,DebugPreviewController,DiagnosticRequest,OperationSample,OperationsController}.java \
 scripts/console-business/Lab.java
java -Dapi.version=1.40 -cp "$E:$classpath" com.recsys.console.business.Lab "$E/port" >"$E/service.log" 2>&1 &
lab=$!
for _ in {1..180}; do
  if [[ -s "$E/port" ]]; then break; fi
  kill -0 "$lab"
  sleep 1
done
[[ -s "$E/port" ]] || { echo "隔离宿主未就绪" >&2; exit 1; }
port=$(cat "$E/port")
[[ "$port" =~ ^[1-9][0-9]{3,4}$ ]] && ((port <= 65535)) || exit 1
export RECSYS_GATEWAY="http://127.0.0.1:$port"
export VITE_CONSOLE_FEATURES=business,business-writes,business-preview,operations,operation-writes VITE_AUTH_MODE=legacy
export UI_PORT
UI_PORT=$(python3 -c "import socket; s=socket.socket(); s.bind(('127.0.0.1',0)); print(s.getsockname()[1])")
cd console
node_modules/.bin/vite --host 127.0.0.1 --port "$UI_PORT" --strictPort >"$E/vite.log" 2>&1 &
vite=$!
ready=false
for _ in {1..60}; do
  if curl --noproxy '*' -fsS "http://127.0.0.1:$UI_PORT/api/console/access" 2>/dev/null | grep -q '"scope":"lab"'; then ready=true; break; fi
  kill -0 "$vite"
  sleep 1
done
[[ "$ready" == true ]] || { echo "未确认隔离身份" >&2; exit 1; }
kill -0 "$vite"
node ../scripts/console-business/operations.cjs
node ../scripts/console-business/operation-contract.cjs
node ../scripts/console-business/flow.cjs
node ../scripts/console-business/writes.cjs
