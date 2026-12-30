#!/usr/bin/env bash
# V23/V24 仅串行执行独占容器夹具。没有外部证据时只能证明本地契约。
set -euo pipefail
cd "$(dirname "$0")/.."
export JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS:-} -XX:ActiveProcessorCount=2"
python3 scripts/test_recovery_evidence.py
modules=recsys-ad,recsys-ad-serving,recsys-advertiser,recsys-rec-engine,recsys-behavior,recsys-streaming,recsys-console,recsys-offline
tests=(
  BudgetAccountPostgresTest ClickSettlementPostgresTest ConversionSettlementPostgresTest
  BillingRecoveryPostgresKafkaTest ReconciliationPostgresTest ReconciliationOnlinePostgresTest
  CatalogLeaseExitTest CatalogRecoveryTest CatalogProjectionPostgresTest CatalogProjectionKafkaTest
  BehaviorEventsKafkaTest NaturalEventsKafkaTest SeenRecoveryPostgresTest SeenRecoveryKafkaRedisTest
  FeatureRecoveryTest SessionProjectionTest
  FinanceCommandPostgresTest CampaignBudgetPostgresTest CampaignPostgresTest
  PilotDeliveryPostgresTest ConversionInboxPostgresTest PilotTradeLoopbackPostgresTest
  SimulationCatalogPostgresTest AdSimulationPostgresTest ExperiencePostgresTest ObservationPostgresTest
  PersonalDeliveryPostgresTest ModelRegistryPostgresTest FeatureParityJobTest
)
marker=$(mktemp)
trap 'rm -f "$marker"' EXIT
mvn -B -am -pl "$modules" -Dsurefire.failIfNoSpecifiedTests=false \
  "-Dtest=$(IFS=,; echo "${tests[*]}")" test
# -am 包含无匹配测试的依赖模块，必须单独检查每个要求执行的 suite。
python3 - "$marker" "${tests[@]}" <<'PY'
import sys
import xml.etree.ElementTree as ET
from pathlib import Path
since = Path(sys.argv[1]).stat().st_mtime_ns
for suite in sys.argv[2:]:
    paths = [p for p in Path(".").glob(f"recsys-*/target/surefire-reports/TEST-*.{suite}.xml")
             if p.stat().st_mtime_ns >= since]
    if len(paths) != 1:
        raise SystemExit(f"验证缺失或重复 {suite}")
    result = ET.parse(paths[0]).getroot()
    if int(result.attrib["tests"]) < 1 or any(int(result.attrib[k]) for k in ("skipped","errors","failures")):
        raise SystemExit(f"验证未全部通过 {suite}")
PY
if [[ $# -gt 0 ]]; then
    python3 scripts/recovery_evidence.py "$1"
else
    echo '只执行本地契约。未提供隔离环境恢复快照，不得据此切换。'
fi
