#!/usr/bin/env python3
"""S25 离线核对隔离演练快照。只读，不修改位点、不连接业务系统、不发切换命令。"""
import argparse
import datetime as dt
import hashlib
import json
from pathlib import Path
from zoneinfo import ZoneInfo

MODES = {"in-process", "grpc"}
FAMILIES = {"CPM", "CPC", "CPA"}
DOMAINS = {"billing", "natural", "catalog", "seen", "features"}
FAULTS = {"before_send", "after_ack", "before_offset", "shard_pause", "redis_loss",
          "flink_restart", "stale_lease", "lost_response", "old_client", "midnight", "rollback"}
TZ = ZoneInfo("Asia/Shanghai")


def check(ok, code):
    if not ok:
        raise ValueError(code)


def natural(n):
    check(type(n) is int and n >= 0, "invalid_nonnegative_integer")
    return n


def identity(value):
    check(type(value) is str and value.strip(), "empty_identity")
    return value


def index(rows, *keys):
    check(type(rows) is list and rows, "empty_inventory")
    result = {}
    for row in rows:
        key = tuple(identity(row[k]) for k in keys)
        check(key not in result, "duplicate_identity")
        result[key] = row
    return result


def reconcile(run):
    """按原预算日和最小金额单位重算期初、待办、账本与最终投影。"""
    check(set(run["faults"]) >= FAULTS, "fault_coverage")
    check(run["writers"] == [["old"], [], ["new"], [], ["old"]], "writer_fence")
    accounts = index(run["accounts"], "account", "currency", "day")
    totals = {k: [0, 0, 0] for k in accounts}
    obligations = index(run["obligations"], "qualification")
    check({o["family"] for o in obligations.values()} == FAMILIES, "families")
    records = index(run["ledger"], "qualification")
    check(set(records) <= set(obligations), "orphan_charge")
    check(len({identity(v["receipt"]) for v in records.values()}) == len(records), "duplicate_receipt")
    events = set()
    for key, row in obligations.items():
        day = dt.datetime.fromtimestamp(natural(row["issuedMs"]) // 1000, TZ).date().isoformat()
        account = (row["account"], row["currency"], day)
        check(account in totals, "budget_day")
        amounts = totals[account]
        amount = natural(row["micros"])
        check(amount > 0 and row["before"] in ("HELD", "WAITING", "CAPTURED"), "opening_state")
        amounts[0 if row["before"] == "CAPTURED" else 1] += amount
        if row["after"] == "RELEASED":
            check(key not in records and row["before"] != "CAPTURED", "released_charge")
            continue
        check(row["after"] == "CAPTURED" and key in records, "unresolved_obligation")
        entry = records[key]
        check((entry["account"], entry["currency"], entry["day"]) == account, "wrong_account_day")
        check(entry["family"] == row["family"] and natural(entry["micros"]) == amount
              and entry["receipt"] == identity(row["receipt"]), "ledger_mismatch")
        event = identity(entry["event"])
        check(event not in events and entry["origin"] == "authority", "duplicate_or_legacy_event")
        events.add(event)
        amounts[2] += amount
    for k, row in accounts.items():
        charged, held, final = totals[k]
        check(natural(row["openingCharged"]) == charged and natural(row["openingHeld"]) == held, "opening")
        check(natural(row["held"]) == 0 and natural(row["charged"]) == final, "balance")
        check(max(charged + held, final) <= natural(row["limit"]), "limit")
    for key in ("outboxPublished", "inbox", "projection"):
        check(type(run[key]) is list and len(run[key]) == len(events) and set(run[key]) == events, key)


def verify(doc, *, measure_only=False):
    check(doc["isolated"] is True and doc["externalSending"] is False and doc["realCharging"] is False,
          "unsafe_target")
    check(set(doc["runs"]) == MODES, "host_coverage")
    for run in doc["runs"].values():
        reconcile(run)
    for key in ("oldImage", "newImage", "oldClient", "newClient", "eventVersion", "configVersion",
                "keyVersion", "backup", "flinkCheckpoint", "migration", "revocation", "deletion"):
        identity(doc["refs"][key])
    check(doc["refs"]["oldImage"] != doc["refs"]["newImage"], "same_image")
    check(doc["refs"]["oldClient"] != doc["refs"]["newClient"], "same_client")
    check(doc["restoredRefs"] == doc["refs"], "version_or_scope_drift")
    # 清单取自故障前，恢复侧的分区子集不能替代完整清单。
    keys = ("cluster", "topic", "group", "partition")
    before = index(doc["offsets"], *keys)
    after = index(doc["resumed"], *keys)
    check(before.keys() == after.keys(), "partition_inventory")
    for key, old in before.items():
        row = after[key]
        offset = natural(old["next"])
        check(natural(row["earliest"]) <= offset <= natural(row["end"]), "history_lost")
        check(natural(row["start"]) == offset and natural(row["appliedNext"]) == row["end"], "offset_gap")

    fault, ready, checked, drained = [natural(doc[k]) for k in ("faultMs", "readyMs", "checkedMs", "drainedMs")]
    check(fault <= ready <= checked and fault <= drained, "clock")
    # 未签发目标时仍能测量，缺少来源证明始终拒绝。调用者不能用测量选项掩盖已登记的超标结果。
    check(set(doc["sources"]) == DOMAINS, "missing_domain")
    if measure_only:
        check("approvedTargets" not in doc, "targets_present")
        targets = None
    else:
        targets = doc["approvedTargets"]
        identity(targets["approvalRef"])
        check(set(targets["sources"]) == DOMAINS, "missing_domain")
    result = {"rtoMs": checked - fault, "drainMs": drained - fault, "sources": {}, "switchAuthorized": False}
    passed = None if measure_only else result["rtoMs"] <= natural(targets["rtoMs"])
    for key, source in doc["sources"].items():
        check(identity(source["expectedDigest"]) == source["restoredDigest"], "state_divergence")
        latest, recovered, count, continuous = [natural(source[k]) for k in
                                                ("committedMs", "continuousMs", "committedRows", "continuousRows")]
        check(recovered <= latest <= fault and continuous <= count, "recovery_point")
        rpo, lost = latest - recovered, count - continuous
        if not measure_only:
            target = targets["sources"][key]
            limit_ms, limit_rows = natural(target["rpoMs"]), natural(target["lostRows"])
            passed &= rpo <= limit_ms and lost <= limit_rows
        result["sources"][key] = {"rpoMs": rpo, "lostRows": lost}
    result["withinTargets"] = passed
    return result


def unique(pairs):
    check(len(dict(pairs)) == len(pairs), "duplicate_json_key")
    return dict(pairs)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("snapshot", type=Path)
    parser.add_argument("--measure-only", action="store_true", help="仅测量尚未签发恢复目标的快照，退出码 3")
    args = parser.parse_args()
    try:
        with args.snapshot.open("rb") as stream:
            raw = stream.read(16 * 1024 * 1024 + 1)
        check(len(raw) <= 16 * 1024 * 1024, "size")
        result = verify(json.loads(raw, object_pairs_hook=unique), measure_only=args.measure_only)
        result["sha256"] = hashlib.sha256(raw).hexdigest()
        print(json.dumps(result, sort_keys=True))
        if args.measure_only:
            return 3
        return 0 if result["withinTargets"] else 1
    except (ValueError, KeyError, TypeError, OSError, OverflowError, RecursionError, AttributeError) as err:
        code = str(err) if type(err) is ValueError and str(err).isidentifier() else "invalid_evidence"
        print(json.dumps({"blocked": code, "switchAuthorized": False}))
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
