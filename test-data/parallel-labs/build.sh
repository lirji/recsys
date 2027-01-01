#!/usr/bin/env bash
# 已有 business/ 后，调用项目原有隔离测试与离线作业，拒绝覆盖上次导出。
set -euo pipefail
umask 077
if [[ $# != 1 || ! -f "$1/business/manifest.json" ]]; then
  echo "用法 bash test-data/parallel-labs/build.sh <包含 business/ 的目录>" >&2
  exit 2
fi
root=$(cd "$1" && pwd -P)
cd "$(dirname "$0")/../.."
out="$root/labs"
mkdir "$out"
export NACOS_ADDR='127.0.0.1:1' NACOS_DISCOVERY=false
mvn -B -DuseFilter=true -pl recsys-offline -am package \
  -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=FrozenAdCvrPostgresTest,VerifiedExperimentJobTest,ObjectiveSamplesJobTest \
  "-Dbatch2.cvr=$out/cvr" "-Dexperiment.test.export=$out/experiment"
python3 -B scripts/check_local_objectives.py --jar recsys-offline/target/recsys-offline-*.jar \
  --output "$out/objectives" --samples-only
python3 -B test-data/parallel-labs/pack.py "$root" --assemble
