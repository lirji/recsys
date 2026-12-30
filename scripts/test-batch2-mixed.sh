#!/usr/bin/env bash
# 仅在本地合成网关和容量基线达标后运行。每组单独启动、保留失败窗口、禁止覆盖旧证据。
set -euo pipefail
cd "$(dirname "$0")/.."
umask 077
unset GEMINI_API_KEY
export JAVA_TOOL_OPTIONS="-XX:ActiveProcessorCount=2 -Xmx768m" NACOS_ADDR=127.0.0.1:1 NACOS_DISCOVERY=false
base=$(mktemp -d "${TMPDIR:-/tmp}/batch2-mixed.XXXXXXXX")
printf 'evidence=%s\n' "$base"
git rev-parse HEAD >"$base/revision"
bundle="$PWD/recsys-gateway/target/recsys-gateway-1.0.0-SNAPSHOT.jar"
test -f "$bundle"
shasum -a 256 "$bundle" >"$base/gateway.sha256"
python3 -B scripts/check_isolated_feed_load.py "${1:?请提供本轮通过的网关请求账}" >"$base/baseline.json"
shift
if (( $# == 0 )); then set -- smoke alone background fault; fi
for mode in "$@"; do
    case "$mode" in smoke|alone|background|fault) ;; *) exit 2 ;; esac
    log="$base/$mode.log"
    test ! -e "$log"
    echo "running $mode"
    mvn -o -B -DuseFilter=true -pl recsys-rec-engine -am test -Dsurefire.failIfNoSpecifiedTests=false \
        '-Dtest=MixedGatewayProbe#compare' -Dprobe.initialize=true -Drecsys.behavior.seen-source=db \
        -Drecsys.recall.cache-budget.reject-unavailable-feed=true -Drecsys.recall.cache-budget.timed-refresh=true -Drecsys.recall.cache-budget.share-hot=true \
        -Drecsys.recall.cache-budget.refresh-ahead-ms=600 -Dprobe.gateway="$bundle" \
        -Dbatch2.mode="$mode" -Dbatch2.mixed="$base/$mode" >"$log" 2>&1
    grep -q 'Tests run: 1, Failures: 0, Errors: 0, Skipped: 0, .*MixedGatewayProbe' "$log"
    if [[ "$mode" != smoke ]]; then python3 -B scripts/check_batch2_mixed.py "$base/$mode"; fi
done
