#!/usr/bin/env bash
# 已就绪执行器对照。独立源码快照和 target，失败保留 XML，不重跑失败用例。
set -euo pipefail
cd "$(dirname "$0")/.."
out=$(mktemp -d "${TMPDIR:-/tmp}/recall-matrix.XXXXXXXX")
printf 'evidence=%s\n' "$out"
unset GEMINI_API_KEY
export JAVA_TOOL_OPTIONS="-XX:ActiveProcessorCount=2 -Xmx768m"
java -version >"$out/java.log" 2>&1
grep -Eq 'version "21(\.|")' "$out/java.log" || { echo 'requires JDK 21' >&2; exit 1; }
git rev-parse HEAD >"$out/base"
mkdir "$out/test"
# 只复制本地构建所需源码，记录实际输入摘要，包含未提交改动。
for file in pom.xml */pom.xml; do
    mkdir -p "$out/test/$(dirname "$file")"
    cp "$file" "$out/test/$file"
done
for module in recsys-common recsys-persistence recsys-recall; do
    cp -R "$module/src" "$out/test/$module/"
done
(cd "$out/test"; find . -type f -exec shasum -a 256 {} + | sort >"$out/inputs.sha256")
cp -R "$out/test" "$out/build"
cd "$out/test"
status=0
modules=recsys-common,recsys-persistence,recsys-recall
# Mac 宿主只有 load；Linux 同步记录当前 cgroup 累计限流与配额，按轮计算差值。
record_host_load() {
    date -u
    uptime
    if [[ -r /sys/fs/cgroup/cpu.stat ]]; then cat /sys/fs/cgroup/cpu.stat; fi
    if [[ -r /sys/fs/cgroup/cpu.max ]]; then cat /sys/fs/cgroup/cpu.max; fi
}
for mode in alone concurrent; do
    for i in {1..10}; do
        prefix="$out/$mode-$i"
        record_host_load >"$prefix.host"
        export JAVA_TOOL_OPTIONS="-XX:ActiveProcessorCount=2 -Xmx768m -Xlog:gc:file=$prefix-%p.gc"
        if [[ "$mode" == concurrent ]]; then
            (cd "$out/build"; mvn -B -o -pl "$modules" clean test-compile) >"$prefix.build" 2>&1 &
            builder=$!
        fi
        report=recsys-recall/target/surefire-reports/TEST-com.recsys.recall.RecallResourceTest.xml
        if ! mvn -B -o -pl "$modules" test -Dtest=RecallResourceTest -Dsurefire.failIfNoSpecifiedTests=false >"$prefix.log" 2>&1; then
            echo "Missing XML or unsuccessful build: $prefix" >&2
            status=1
        fi
        if [[ "$mode" == concurrent ]]; then wait "$builder" || status=1; fi
        record_host_load >>"$prefix.host"
        if [[ -f "$report" ]]; then
            mv "$report" "$prefix.xml"
            grep 'mixed-load' "$prefix.log" || status=1
            grep -Eq 'Tests run: [1-9][0-9]*, Failures: 0, Errors: 0, Skipped: 0, .*RecallResourceTest' "$prefix.log" || status=1
        else
            echo "Missing XML or unsuccessful build: $prefix" >&2
            status=1
        fi
    done
done
exit "$status"
