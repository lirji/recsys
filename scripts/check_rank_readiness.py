#!/usr/bin/env python3
"""只读检查本机 Docker 的 ONNX 实验准入缺口。运行 python3 scripts/check_rank_readiness.py。

退出码 1 表示发现配置缺口，2 表示部分资源无法核验。默认仅检查静态条件。
--runtime 另查引擎进程累计计数，历史回退、空召回或兜底不可用返回 1，无 ONNX 样本返回 2。
--window 秒数 改为两次采样，跨启动或计数重置须重新取窗。仅观测进程，不推断普通流量的采用率或交付数。
不切换指针、不调用实验接口、不创建授权或回退配置，不代表成员已经实际接流。
"""
import argparse
import hashlib
from collections import Counter
from decimal import Decimal
import json
import re
import runpy
import sys
import time
from pathlib import Path

guard = runpy.run_path(str(Path(__file__).with_name("check-runtime-config.py")))
docker = guard["docker"]
VERSIONS = "RECSYS_EXPERIMENT_VERSIONS_ENABLED"
SCOPE = "RECSYS_INTEGRATION_SCOPE"
INSTANCE = "RECSYS_EXPERIMENT_VERSIONS_INSTANCE"
DIGEST = r"[a-f0-9]{64}"
REVISION = "org.opencontainers.image.revision"
SCOPE_ID = r"[A-Za-z0-9_-]{1,48}"
GENERATION = r"[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}"


def inspect_service(name, project, service):
    obj, = json.loads(docker("container", "inspect", name))
    labels = obj["Config"]["Labels"]
    if (labels.get("com.docker.compose.project") != project
            or labels.get("com.docker.compose.service") != service
            or not obj["State"]["Running"]):
        raise ValueError("容器未运行或不属于预期项目")
    return obj


def service_spec(obj):
    return {
        "environment": guard["container_env"](obj["Config"]["Env"]),
        "volumes": [dict(type=m["Type"], source=m["Source"], target=m["Destination"],
                         read_only=not m["RW"]) for m in obj["Mounts"]],
    }


def rollback_image(obj, name):
    """只检查当前运行镜像是否另有可复用的本地版本标签，不能以 latest 作为回退依据。"""
    revision = obj["Config"]["Labels"].get(REVISION, "")
    image = obj["Image"]
    if not re.fullmatch("[a-f0-9]{40}", revision) or not re.fullmatch("sha256:" + DIGEST, image):
        return False
    tag = name + ":rev-" + revision[:12]
    local, = json.loads(docker("image", "inspect", tag))
    if local["Id"] != image or local["Config"]["Labels"].get(REVISION) != revision:
        return False
    return revision[:12] + " " + image


def check_origin(engine):
    """已核对挂载和文件后，拒绝把项目自带的隔离探针当成正式制品。"""
    env = engine["environment"]
    source, = [m["source"] for m in engine["volumes"] if m["target"] == env[guard["RANK_DIR"]]]
    with (Path(source) / "manifest.json").open("rb") as stream:
        payload = stream.read(65537)
    if len(payload) > 65536 or hashlib.sha256(payload).hexdigest() != env[guard["RANK_SHA"]]:
        return False
    manifest = json.loads(payload)
    return (manifest.get("codeRevision") not in {None, "", "local", "ci"}
            and manifest.get("bundleId") not in {None, "", "local-verification", "ci-probe"})


RANK = "recsys_rank_total"
EMPTY = "recsys_recommend_empty_total"
HOT = "recsys_recall_hot_failure_total"
REQUESTS = "recsys_recall_requests_total"
EXECUTION = "recsys_recall_execution_total"
DURATION = "recsys_recommend_duration_seconds_count"


def counters(metrics, window=False):
    """保留逐标签原始计数，聚合后才查重置会被其他序列的增长掩盖。"""
    labels = {RANK: {"requested", "served", "reason"}, EMPTY: {"stage"}, HOT: {"source", "reason"},
              REQUESTS: {"outcome"}, EXECUTION: {"outcome"}}
    if window:
        labels[DURATION] = {"rank", "outcome", "cold"}
    counts = {}
    for line in metrics.splitlines():
        name = line.split("{", 1)[0].split(" ", 1)[0]
        if name not in labels:
            continue
        match = re.fullmatch(r'\w+\{([a-z_]+="[a-zA-Z0-9_.-]+"(?:,[a-z_]+="[a-zA-Z0-9_.-]+")*,?)\}\s+'
                             r'(\d+(?:\.\d+)?(?:[eE][+-]?\d{1,3})?)', line)
        if not match:
            raise ValueError()
        pairs = re.findall(r'([a-z_]+)="([^"]+)"', match[1])
        tags = dict(pairs)
        key = (name, tuple(sorted(pairs)))
        count = Decimal(match[2])
        if (len(tags) != len(pairs) or not labels[name] <= tags.keys() or key in counts
                or count != count.to_integral_value()):
            raise ValueError()
        counts[key] = int(count)
    return counts


def window_rows(first, last):
    """容器相同仍可能重启 JVM。启动时间变化、序列消失或回退时不跨窗相减。"""
    def started(metrics):
        line, = [line for line in metrics.splitlines() if line.startswith("process_start_time_seconds ")]
        _, raw = line.split()
        stamp = Decimal(raw)
        if not stamp.is_finite() or stamp <= 0:
            raise ValueError()
        return stamp

    before, after = counters(first, True), counters(last, True)
    if started(first) != started(last) or any(after.get(k, -1) < n for k, n in before.items()):
        raise ValueError()
    return summarize({k: n - before.get(k, 0) for k, n in after.items()}, window=True)


def runtime_rows(metrics):
    return summarize(counters(metrics))


def summarize(counts, window=False):
    period = "同窗" if window else "进程累计"
    pages = Counter()
    ranked = 0
    fallback = Counter()
    sources = Counter()
    outcomes = Counter()
    served = misses = unavailable = 0
    for (name, pairs), count in counts.items():
        tags = dict(pairs)
        if name == DURATION:
            pages[tags["outcome"]] += count
        elif name == EMPTY:
            if tags["stage"] == "recall":
                misses += count
        elif name == HOT:
            sources[tags["source"], tags["reason"]] += count
        elif name == REQUESTS:
            outcomes[tags["outcome"]] += count
        elif name == EXECUTION:
            if tags["outcome"] == "feed_fallback_unavailable":
                unavailable += count
        elif name == RANK:
            ranked += count
            if tags["requested"] != "onnx":
                continue
            if tags["served"] == "onnx" and tags["reason"] == "ok":
                served += count
            else:
                fallback[tags["reason"]] += count
    failed = sum(fallback.values())
    total = served + failed
    status = "未核实" if not total else "缺口" if failed else "通过"
    label = "同窗 ONNX 已完成决策" if window else "进程累计 ONNX 请求"
    rows = [(status, f"{label} {total}，实际服务 {served}，回退或异常 {failed}")]
    rows.extend(("线索", f"{reason} {value}") for reason, value in sorted(fallback.items()) if value)
    no_empty = "同窗未见正值空召回计数" if window else "累计快照中未见正值空召回计数"
    rows.append(("缺口" if misses else "线索", f"{period}空召回 {misses}" if misses else no_empty))
    # 读取超时可能由另一路补齐。各计数口径不同，不能相加或直接归到某一次空页。
    if unavailable:
        rows.append(("缺口", f"{period}普通 feed 双路兜底不可用 {unavailable}"))
    rows.extend(("线索", f"召回请求 {outcome} {n}") for outcome, n in sorted(outcomes.items()) if n)
    rows.extend(("线索", f"热门读取 {source} {reason} {n}") for (source, reason), n in sorted(sources.items()) if n)
    if window:
        pages_total = sum(pages.values())
        rows.append(("线索", f"同窗编排请求 {pages_total}，排序完成 {ranked}，缓存直接返回 {pages['cache']}，编排异常 {pages['error']}"))
        # 影子、调试、跨窗在途及异常都可能使两种计数无法配对。不能把差额直接算作未排序。
        if pages["error"] or pages_total != ranked + pages["cache"] + pages["empty"] or pages["empty"] != misses:
            rows[0] = ("未核实", rows[0][1])
            rows.append(("未核实", "编排与排序无法逐项对齐，需独立核对失败请求和排序入口"))
        rows.append(("线索", "进程计数可能含调试或影子，普通请求采用率、未排序及交付件数需独立逐请求证据"))
    return rows


def sample_engine(engine, window):
    """两端均通过固定容器 ID 采样，结束后复核同名容器仍为原实例。"""
    def sample():
        return docker("exec", engine["Id"], "curl", "-fsS", "--max-time", "5",
                      "http://127.0.0.1:8081/actuator/prometheus")

    first = sample()
    if window is None:
        return runtime_rows(first)
    time.sleep(window)
    last = sample()
    current = inspect_service("recsys-rec-engine", "recsys", "rec-engine")
    if (current["Id"] != engine["Id"] or current["State"]["StartedAt"] != engine["State"]["StartedAt"]
            or current["Image"] != engine["Image"]):
        raise ValueError()
    rows = window_rows(first, last)
    rows.append(("依据", f"引擎容器 {engine['Id'][:12]}，启动于 {engine['State']['StartedAt']}，采样间隔 {window} 秒"))
    return rows


def audit(runtime=False, window=None):
    rows = []

    def check(label, fn):
        # 每个检查单独收集结果。异常消息及 Docker 返回的环境、路径和清单均不透传。
        try:
            result = fn()
        except guard["DeploymentError"]:
            result = False
        except Exception:
            rows.append(("未核实", label))
            return None
        rows.append(("通过" if result else "缺口", label))
        return result

    apps = {}
    for service in ("rec-engine", "gateway"):
        name = "recsys-" + service
        obj = check(name + " 运行及归属", lambda: inspect_service(name, "recsys", service))
        if obj:
            apps[service] = service_spec(obj)
            if (runtime or window) and service == "rec-engine":
                try:
                    rows.extend(sample_engine(obj, window))
                except Exception:
                    rows.append(("未核实", "引擎采样中断、进程变化或计数异常，请重新取窗" if window else "引擎排序及空召回计数"))
            baseline = check(name + " 本地版本标签与当前镜像一致", lambda: rollback_image(obj, name))
            if baseline:
                rows.append(("依据", name + " " + baseline))
    engine = apps.get("rec-engine", {})
    env = engine.get("environment", {})
    gateway = apps.get("gateway", {}).get("environment", {})
    if gateway:
        check("网关统一认证和安全开关", lambda: gateway.get("RECSYS_EDGE_CASDOOR") == "true"
              and gateway.get("RECSYS_SECURITY_ENABLED") == "true")
        check("网关已启用实验版本", lambda: gateway.get(VERSIONS) == "true")
    cache = "dev-infra-recsys-redis-1"
    redis = check("项目 Redis 运行及归属", lambda: inspect_service(cache, "dev-infra", "recsys-redis"))
    if not engine:
        return rows

    scope = env.get(SCOPE, "")
    member = env.get(INSTANCE, "")
    check("引擎和网关启用同一非空授权范围", lambda: re.fullmatch(SCOPE_ID, scope)
          and gateway.get(SCOPE) == scope)
    check("引擎安全开关已启用", lambda: env.get("RECSYS_SECURITY_ENABLED") == "true")
    check("引擎已启用实验版本", lambda: env.get(VERSIONS) == "true")
    check("实例名符合成员标识规则", lambda: re.fullmatch("[A-Za-z0-9][A-Za-z0-9_.:-]{0,119}", member)
          and member not in {"constructor", "prototype", "__proto__"})
    check("已启用模型准入", lambda: env.get(guard["ADMISSION"]) == "true")
    check("反馈口径为 v2", lambda: env.get(guard["POLICY"]) == "v2")
    recall = check("四路召回包只读挂载及文件摘要", lambda: guard["check_recall_bundle"](engine))
    if recall:
        check("召回包与授权范围相同", lambda: scope == recall["scope"])

    bundle = check("精排目录及清单摘要已配置", lambda: env.get(guard["RANK_DIR"])
                   and re.fullmatch(DIGEST, env.get(guard["RANK_SHA"], "")))
    check("独立参考探针及摘要已配置", lambda: env.get(guard["PROBE_FILE"])
          and re.fullmatch(DIGEST, env.get(guard["PROBE_SHA"], "")))
    probe = None
    if bundle:
        probe = check("精排包、探针内容及版本绑定", lambda: guard["check_rank_bundle"](engine, recall))
        if probe:
            check("精排包已标识来源且未使用本地或 CI 探针包", lambda: check_origin(engine))
    release = env.get(guard["RELEASE"], "")
    pinned = check("引擎显式固定特征代", lambda: re.fullmatch(SCOPE_ID + ":" + GENERATION, release))
    if pinned:
        check("固定特征代与授权范围一致", lambda: release.split(":")[0] == scope)

    if redis:
        check("引擎使用项目 Redis", lambda: env.get("REDIS_HOST") == "recsys-redis"
              and env.get("REDIS_PORT", "6379") == "6379")
        if pinned and probe:
            def verify():
                guard["check_feature_manifest"](cache, probe)
                return True
            check("固定代清单、数据集、摘要、热门榜数量及有效期", verify)
        else:
            rows.append(("缺口", "缺少可配对的特征代或探针，不能核验 Redis 清单"))
        # active 只提供准备线索。回退时旧实例可能仍合法固定在非 active 的特征代。
        source = (recall or {}).get("scope", "") or scope
        if re.fullmatch(SCOPE_ID, source):
            try:
                raw = docker("exec", cache, "redis-cli", "--json", "GET", "rec:" + source + ":active")
                active = json.loads(raw)
                if active is None:
                    detail = "无指针"
                elif not isinstance(active, str) or not re.fullmatch(re.escape(source) + ":" + GENERATION, active):
                    detail = "指针格式异常"
                else:
                    detail = "与固定代一致" if active == release else "存在，未与引擎固定代对齐"
                rows.append(("线索", "召回或授权范围内的 Redis active " + detail))
            except Exception:
                rows.append(("未核实", "Redis active 指针"))
    return rows


def main(argv=()):
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--window", type=int, metavar="SECONDS", help="对同一引擎间隔 1～300 秒取增量")
    mode.add_argument("--runtime", action="store_true", help="读取当前引擎进程累计计数")
    args = parser.parse_args(argv)
    if args.window is not None and not 1 <= args.window <= 300:
        parser.error("取窗间隔须为 1～300 秒")
    try:
        rows = audit(args.runtime, args.window)
    except Exception:
        print("未核实  Docker 元数据无法安全解析")
        return 2
    for status, label in rows:
        print("[" + status + "]", label)
    print("另验  制品发布批准、目标成员批次、逐实例 READY、特征逐键复核、旧配置和旧代可用性及回退演练")
    return 2 if any(s == "未核实" for s, _ in rows) else int(any(s == "缺口" for s, _ in rows))


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
