#!/usr/bin/env python3
"""本机部署检查。Compose 展开值和容器环境只在内存中比较。"""

import argparse
import hashlib
import json
import os
import re
import socket
import subprocess
import sys
import time
from pathlib import Path
from urllib.parse import urlencode
from urllib.request import Request, urlopen

INFRA = ("recsys-postgres", "recsys-redis", "recsys-kafka", "recsys-nacos")
SERVICE = {
    "console-api": "recsys-console",
    "user": "recsys-user-service",
    "content": "recsys-content-service",
}


class DeploymentError(ValueError):
    """仅使用预定义的无敏感信息诊断。"""


def require(ok, reason):
    if not ok:
        raise DeploymentError(reason)


def docker(*args):
    return subprocess.check_output(
        ["docker", *args], stderr=subprocess.DEVNULL, text=True, timeout=25
    ).strip()


def read(url):
    with urlopen(url, timeout=4) as response:
        return json.load(response)


def configs(args):
    app = ["-p", "recsys", "-f", args.app]
    if os.getenv("RECSYS_COMPOSE_OVERRIDE"):
        app.extend(["-f", os.environ["RECSYS_COMPOSE_OVERRIDE"]])
    enabled = os.getenv("RECSYS_RANK_BUNDLE_ENABLED", "false")
    require(enabled in ("true", "false"), "精排包开关无效")
    if enabled == "true":
        app.extend(["-f", str(Path(args.app).with_name("compose.rank-bundle.yml"))])
    admission = os.getenv(ADMISSION, "false")
    require(admission in ("true", "false"), "精排准入开关无效")
    if admission == "true":
        require(enabled == "true", "精排准入需要只读模型包")
        app.extend(["-f", str(Path(args.app).with_name("compose.model-admission.yml"))])
    a = json.loads(
        docker(
            "compose",
            *app,
            "--profile",
            "apps",
            "--profile",
            "console",
            "config",
            "--format",
            "json",
        )
    )
    b = json.loads(
        docker(
            "compose",
            "--env-file",
            args.env,
            "-f",
            args.infra,
            "--profile",
            "recsys",
            "config",
            "--format",
            "json",
        )
    )
    require((a["name"], b["name"]) == ("recsys", "dev-infra"), "项目归属不匹配")
    require(
        a["networks"]["dev-infra"]["name"] == b["networks"]["dev-infra"]["name"],
        "网络不一致",
    )
    return a, b


def check_recall_bundle(service):
    """仅校验显式发布的只读召回目录，避免进程存活却因缺文件降级。"""
    env = service["environment"]
    warmup = env.get("RECSYS_RECALL_BUNDLE_WARMUP", "false")
    require(warmup in ("true", "false"), "召回预热开关必须是 true 或 false")
    if env.get("RECSYS_RECALL_BUNDLE_ENABLED") != "true":
        require(warmup == "false", "召回预热需要启用发布包")
        return
    target = env.get("RECSYS_RECALL_BUNDLE_DIRECTORY")
    binds = [
        v for v in service.get("volumes", [])
        if v.get("target") == target and v["type"] == "bind" and v.get("read_only")
    ]
    require(len(binds) == 1, "召回目录必须只读挂载")
    root = Path(binds[0]["source"])
    require(root.is_dir() and not root.is_symlink(), "召回目录不可用")

    def verified(name, expected, size):
        path = root / name
        require(
            not path.is_symlink() and path.is_file() and 0 < path.stat().st_size <= size,
            "召回文件不可用 " + name,
        )
        raw = path.read_bytes()
        require(hashlib.sha256(raw).hexdigest() == expected, "召回文件摘要不符 " + name)
        return raw

    data = json.loads(verified("manifest.json", env.get("RECSYS_RECALL_BUNDLE_SHA256"), 32768))
    require(data.get("host") == "rec-engine" and data.get("schemaVersion") == 1, "召回清单不匹配")
    for name in (
        "user_tower.onnx", "tower_schema.json", "mind_user.onnx", "mind_schema.json",
        "mind_item_vocab.csv", "tiger.onnx", "tiger_schema.json", "lightgcn_schema.json",
    ):
        verified(name, data["files"].get(name), 65536 if name.endswith(".json") else 64 << 20)
    return data


RANK_DIR = "RECSYS_RANK_ONNXBUNDLEDIR"
RANK_SHA = "RECSYS_RANK_ONNXBUNDLESHA256"


ADMISSION = "RECSYS_EXPERIMENT_VERSIONS_MODEL_ADMISSION"
PROBE_FILE = "RECSYS_RANK_PROBE_FILE"
PROBE_SHA = "RECSYS_RANK_PROBE_SHA256"
RELEASE = "RECSYS_FEATURE_RELEASE"
POLICY = "RECSYS_FEEDBACK_POLICY"


def check_feature_manifest(container, probe):
    """只查固定代，不能跟随 active 指针，否则旧实例无法复核或回退。"""
    key = "rec:" + probe["release"] + ":manifest"
    raw = json.loads(docker("exec", container, "redis-cli", "--json", "GET", key))
    require(isinstance(raw, str) and len(raw) <= 448, "Redis 特征清单缺失或过长")
    parts = raw.split("|")
    counts, digests = {"v2": (5, 1), "v3": (11, 1), "v4": (12, 3)}.get(parts[0], (0, 0))
    require(counts and len(parts) == 2 + counts + digests
            and all(re.fullmatch("[1-9][0-9]{0,11}", n) for n in parts[2:2 + counts])
            and all(re.fullmatch("[a-f0-9]{64}", d) for d in parts[-digests:])
            and parts[1] == probe["dataset"]
            and hashlib.sha256(raw.encode()).hexdigest() == probe["featureDigest"],
            "Redis 特征清单缺失或与精排探针不一致")
    # v2～v4 共享前五个计数，最后一个为热榜成员数。不能用旧榜或 active 代替固定代。
    hot = "rec:" + probe["release"] + ":recall:hot"
    size = docker("exec", container, "redis-cli", "--raw", "ZCARD", hot)
    require(size == parts[6], "固定代热门榜缺失或数量不符")
    hot_ttl = docker("exec", container, "redis-cli", "--raw", "TTL", hot)
    ttl = docker("exec", container, "redis-cli", "--raw", "TTL", key)
    require(ttl.isdigit() and int(ttl) > 0, "Redis 特征清单有效期异常")
    require(hot_ttl.isdigit() and int(hot_ttl) >= int(ttl), "固定代热门榜有效期异常")


def check_rank_bundle(service, recall):
    """核对只读挂载和已批准的内容，模型实际推理另由 verify-serving-bundle.py 验证。"""
    env = service["environment"]
    admission = env.get(ADMISSION) == "true"
    if RANK_DIR not in env and RANK_SHA not in env:
        require(not admission, "精排准入需要只读模型包")
        return
    target = env.get(RANK_DIR)
    binds = [v for v in service.get("volumes", []) if v["target"] == target]
    require(target and len(binds) == 1 and binds[0]["type"] == "bind"
            and binds[0].get("read_only"), "精排目录必须只读挂载")
    root = Path(binds[0]["source"])
    require(root.is_dir() and not root.is_symlink() and not (root / "model").is_symlink(),
            "精排目录不可用")

    def verified(name, digest, limit):
        path = root / name
        require(not path.is_symlink() and path.is_file() and 0 < path.stat().st_size <= limit,
                "精排文件不可用 " + name)
        checksum = hashlib.sha256()
        with path.open("rb") as stream:
            for block in iter(lambda: stream.read(1 << 20), b""):
                checksum.update(block)
        require(checksum.hexdigest() == digest, "精排文件摘要不符 " + name)
        return path

    manifest = verified("manifest.json", env.get(RANK_SHA), 65536)
    data = json.loads(manifest.read_bytes())
    entries = data.get("strategies", [])
    require(data.get("schemaVersion") == 1 and data.get("host") == "rec-engine"
            and len(entries) == 1 and entries[0].get("code") == "onnx"
            and entries[0].get("required") is True, "精排清单不匹配")
    if recall is not None:
        require(all(data.get(k) and data[k] == recall.get(k) for k in ("scope", "datasetId")),
                "精排与召回的范围或数据集不一致")
    files = entries[0].get("files", [])
    hashes = {f["path"]: f["sha256"] for f in files}
    require(len(files) == 2 and set(hashes) == {"model/model.onnx", "model/feature_order.json"},
            "精排文件集合不匹配")
    for name, digest in hashes.items():
        verified(name, digest, 256 << 20 if name.endswith(".onnx") else 65536)

    if not admission:
        return None
    require(env.get("RECSYS_EXPERIMENT_VERSIONS_ENABLED") == "true"
            and env.get(POLICY) == "v2" and env.get(PROBE_FILE) == target + "/probe.json",
            "精排准入需要实验版本、v2 特征和只读探针")
    require(env.get("REDIS_HOST") == "recsys-redis" and env.get("REDIS_PORT", "6379") == "6379",
            "精排准入需要本项目 Redis")
    probe = json.loads(verified("probe.json", env.get(PROBE_SHA), 32768).read_bytes())
    scope = data.get("scope")
    release = env.get(RELEASE, "")
    require(re.fullmatch(r"[a-zA-Z0-9_-]{1,48}:[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}", release)
            and release.split(":")[0] == scope == probe.get("scope") == env.get("RECSYS_INTEGRATION_SCOPE")
            and release == probe.get("release"), "精排探针与特征版本或授权范围不符")
    require(probe.get("schemaVersion") == 1 and data.get("featureVersion") == "dense-v5"
            and probe.get("manifest") == env[RANK_SHA] and probe.get("artifact") == hashes["model/model.onnx"]
            and re.fullmatch("[a-f0-9]{64}", probe.get("dataset", ""))
            and probe["dataset"] == data.get("datasetId")
            and probe.get("probeRef") and probe["probeRef"] == entries[0].get("probeRef")
            and re.fullmatch("[a-f0-9]{64}", probe.get("featureDigest", "")), "精排探针与模型清单不符")
    return probe


def hot_read_settings(env):
    """预检与运行比对共用应用默认值，撤销覆盖文件后也要能发现旧容器仍启用了刷新。"""
    prefix = "RECSYS_RECALL_CACHEBUDGET_"
    defaults = {"SHAREHOT": "false", "SNAPSHOTTTLMS": "1000", "REFRESHAHEADMS": "0",
                "TIMEDREFRESH": "false", "REJECTUNAVAILABLEFEED": "false"}
    values = {key: env.get(prefix + key, default) for key, default in defaults.items()}
    values["PARALLEL"] = env.get("RECSYS_RECALL_PARALLEL_ENABLED", "true")
    for key in ("SHAREHOT", "TIMEDREFRESH", "REJECTUNAVAILABLEFEED", "PARALLEL"):
        require(values[key] in ("true", "false"), "热门召回开关必须是 true 或 false")
    ttl, lead = values["SNAPSHOTTTLMS"], values["REFRESHAHEADMS"]
    require(all(isinstance(v, str) and re.fullmatch("[0-9]{1,4}", v) for v in (ttl, lead))
            and 0 <= int(lead) < int(ttl) <= 1000, "热门召回刷新窗口无效")
    if values["SHAREHOT"] == "true":
        require(values["PARALLEL"] == "true", "热门召回共享读取依赖并行执行")
    if int(lead):
        require(values["SHAREHOT"] == "true", "热门召回提前刷新依赖共享读取")
    if values["TIMEDREFRESH"] == "true":
        require(int(lead) > 0, "热门召回定时刷新缺少提前量")
    return values


def check_vector_status(engine, console, recall):
    """只读目录模式下，控制台和在线画像必须指向相同的公开版本。"""
    enabled = console.get("RECSYS_CONSOLE_VECTORS_ENABLED", "false")
    require(enabled in ("true", "false"), "向量状态开关无效")
    recent = engine.get("RECSYS_VECTORS_RECENT", "false")
    require(recent in ("true", "false"), "近期向量开关无效")
    if recent == "true":
        require(enabled == "true" and engine.get("RECSYS_VECTORS_SCOPE") == "local48"
                and engine.get("RECSYS_PERSONAL_ENABLED", "false") == "false",
                "近期向量仅适用于本地公开目录普通推荐")
    if enabled != "true":
        return
    version = engine.get("RECSYS_VECTORS_VERSION", "")
    require(recall and engine.get("RECSYS_VECTORS_ENABLED") == "true"
            and engine.get("RECSYS_VECTORS_SCOPE") == recall.get("scope")
            and engine.get("RECSYS_VECTORS_DATASET") == recall.get("datasetId")
            and re.fullmatch("[a-f0-9]{64}", version)
            and version == console.get("RECSYS_VECTORS_VERSION"), "向量版本与召回或控制台不一致")
    require(engine.get("EMBEDDING_PROVIDER") == "none"
            and not any("OPENAI_API_KEY" in env for env in (engine, console)), "公开目录模式禁止在线编码或传入 API 密钥")
    db = engine.get("DERIVED_PG_DB")
    require(db and console.get("VECTOR_STATUS_JDBC_URL") == "jdbc:postgresql://recsys-postgres:5432/" + db
            and console.get("VECTOR_STATUS_USER")
            and console["VECTOR_STATUS_USER"] != engine.get("DERIVED_PG_USER")
            and console.get("VECTOR_STATUS_PASSWORD_FILE"), "向量状态需要同库独立只读账号")


def switches(services):
    args = services["console"]["build"]["args"]
    keys = set(
        filter(None, map(str.strip, args.get("VITE_CONSOLE_FEATURES", "").split(",")))
    )
    required = {
        "operation-writes": "operations",
        "incident-actions": "incidents",
        "catalog-writes": "catalog-commands",
        "experiment-commands": "experiment-versions",
        "registry-writes": "registry",
        "job-commands": "job-runs",
    }
    for key, parent in required.items():
        require(key not in keys or parent in keys, key + " 缺少 " + parent)
    rate = args.get("VITE_EXPERIENCE_SAMPLE_RATE", "0")
    require(re.fullmatch(r"0(\.\d+)?|1(\.0+)?", rate), "采样率格式错误")
    env = services["console-api"]["environment"]
    send = "experience-send" in keys
    require(send == (float(rate) > 0), "采样率与发送开关不符")
    if send:
        require(
            re.fullmatch(
                r"[a-zA-Z0-9][a-zA-Z0-9_.-]{0,47}", args.get("VITE_CONSOLE_BUILD", "")
            ),
            "缺少有效批准构建",
        )
        require(
            all(
                env.get("RECSYS_CONSOLE_EXPERIENCE_" + k) == "true"
                for k in ("CLEANUP", "ENABLED", "SEND")
            )
            and int(
                services["gateway"]["environment"][
                    "RECSYS_CONSOLE_EXPERIENCE_GATEWAYBATCHESPERMINUTE"
                ]
            )
            > 0,
            "接收、清理或网关限额未启用",
        )
    for service in services.values():
        e = service.get("environment", {})
        if e.get("RECSYS_SECURITY_ENABLED") == "true":
            require(
                e.get("RECSYS_INTERNAL_SECRET")
                and "change-me" not in e["RECSYS_INTERNAL_SECRET"],
                "缺少独立内部凭据",
            )
    gateway = services["gateway"]["environment"]
    catalog = services["advertiser"]["environment"]
    engine = services["rec-engine"]["environment"]
    for key in ("AD_CATALOG_ADMISSION", "AD_CATALOG_STRICT_HEADERS"):
        require(gateway.get(key) == catalog.get(key), "目录节点开关不一致 " + key)
    if "catalog-commands" in keys:
        require(catalog.get("AD_CATALOG_RELIABLE") == "true"
                and catalog.get("AD_CATALOG_STRICT_HEADERS") == "true", "目录停写仍需保留可靠查询和严格头")
    if catalog.get("AD_CATALOG_ADMISSION") == "true" or "catalog-writes" in keys:
        require(
            all(
                catalog.get("AD_CATALOG_" + k) == "true"
                for k in ("ADMISSION", "RELIABLE", "STRICT_HEADERS")
            )
            and catalog.get("AD_CATALOG_PUBLISH") != "true",
            "目录可靠写配置不完整",
        )
    if "tuning-history" in keys or engine.get("RECSYS_TUNING_HISTORY") == "true":
        require(engine.get("RECSYS_TUNING_HISTORY") == "true"
                and engine.get("RECSYS_SECURITY_ENABLED") == "true"
                and engine.get("RECSYS_INTEGRATION_SCOPE"), "热配置回读需要已授权的引擎和组织")
    if "operations" in keys or engine.get("RECSYS_OPERATIONS_WRITES") == "true":
        require(engine.get("RECSYS_OPERATIONS_ENABLED") == "true"
                and engine.get("RECSYS_SECURITY_ENABLED") == "true"
                and engine.get("RECSYS_INTEGRATION_SCOPE"), "运营演练缺少受保护的引擎或组织")
    if "operation-writes" in keys:
        require(engine.get("RECSYS_OPERATIONS_WRITES") == "true", "运营演练未允许写入")
    versions = "RECSYS_EXPERIMENT_VERSIONS_ENABLED"
    require(gateway.get(versions) == engine.get(versions), "实验版本开关不一致")
    if "experiment-versions" in keys:
        require(engine.get(versions) == "true", "实验停写仍需保留版本查询")
    if engine.get(versions) == "true":
        require(engine.get("RECSYS_EXPERIMENT_VERSIONS_INSTANCE"), "缺少实验实例标识")
    if (
        engine.get("RECSYS_EXPERIMENT_VERSIONS_COMMANDS") == "true"
        or "experiment-commands" in keys
    ):
        require(
            engine.get(versions) == "true"
            and engine.get("RECSYS_EXPERIMENT_VERSIONS_COMMANDS") == "true"
            and engine.get("RECSYS_EXPERIMENT_VERSIONS_BOOTSTRAP") != "true",
            "实验写入依赖不完整",
        )
    hot_read_settings(engine)
    recall = check_recall_bundle(services["rec-engine"])
    check_vector_status(engine, env, recall)
    probe = check_rank_bundle(services["rec-engine"], recall)
    mode = engine.get("AD_SERVING_MODE", "grpc")
    require(mode in {"grpc", "in-process"}, "未知广告宿主模式")
    for name in ("rec-engine", "ad-serving"):
        host = services.get(name, {}).get("environment", {})
        if any(
            host.get(flag) == "true"
            for flag in (
                "AD_CVR_DFM_ENABLED",
                "AD_UPLIFT_COLLECTION_ENABLED",
                "AD_UPLIFT_SCORING_ENABLED",
            )
        ):
            require(
                name == ("ad-serving" if mode == "grpc" else "rec-engine"),
                "评分开关注入了非接流宿主",
            )
        if host.get("AD_CVR_DFM_ENABLED") == "true":
            require(
                re.fullmatch(
                    "[a-f0-9]{64}", host.get("RECSYS_AD_CVR_MANIFESTSHA256") or ""
                ),
                "缺少 DFM 制品摘要",
            )
    if engine.get("RECSYS_RANK_EVIDENCEENABLED") == "true":
        require(engine.get("RECSYS_RANK_EVIDENCEBUILD"), "缺少排序证据构建号")
    controlled = any(
        k.startswith(
            (
                "RECSYS_CONSOLE_OBSERVATION_",
                "RECSYS_CONSOLE_REGISTRY_",
                "RECSYS_TUNING_HISTORY",
                "RECSYS_CONSOLE_JOBS_",
                "RECSYS_CONSOLE_EXPERIENCE_",
                "RECSYS_EXPERIMENT_VERSIONS_",
                "AD_CATALOG_",
                "RECSYS_CONSOLE_EXPERIMENTCONTEXT_",
            )
        )
        and v == "true"
        for e in (gateway, env, catalog, engine)
        for k, v in e.items()
    )
    for feature, flag in {
        "incidents": "OBSERVATION_INCIDENTS",
        "incident-actions": "OBSERVATION_ACTIONS",
        "series": "OBSERVATION_SERIES",
        "traces": "OBSERVATION_TRACES",
        "experience-read": "EXPERIENCE_READ",
        "experiment-history": "EXPERIMENTCONTEXT_ENABLED",
        "registry": "REGISTRY_ENABLED",
        "registry-writes": "REGISTRY_COMMANDS",
        "job-runs": "JOBS_ENABLED",
        "job-commands": "JOBS_COMMANDS",
    }.items():
        require(
            feature not in keys or env.get("RECSYS_CONSOLE_" + flag) == "true",
            feature + " 宿主未启用",
        )
    if env.get("RECSYS_CONSOLE_REGISTRY_COMMANDS") == "true":
        require(env.get("RECSYS_CONSOLE_REGISTRY_ENABLED") == "true", "版本命令依赖版本查询")
    if env.get("RECSYS_CONSOLE_JOBS_COMMANDS") == "true":
        require(env.get("RECSYS_CONSOLE_JOBS_ENABLED") == "true", "任务命令依赖运行查询")
    if env.get("RECSYS_CONSOLE_JOBS_ENABLED") == "true":
        require(
            (env.get("CONSOLE_JOBS_JDBC_URL") or "").startswith("jdbc:postgresql://")
            and env.get("CONSOLE_JOBS_DB_USER")
            and env.get("CONSOLE_JOBS_DB_PASSWORD"),
            "缺少独立任务投影账号",
        )
    if "readiness" in keys:
        require(
            engine.get(versions) == "true"
            and engine.get("RECSYS_EXPERIMENT_VERSIONS_MODEL_ADMISSION") == "true",
            "缺少模型执行准入",
        )
    require(
        "experiment-versions" not in keys or engine.get(versions) == "true",
        "实验版本宿主未启用",
    )
    require(
        "catalog-pages" not in keys or catalog.get("AD_CATALOG_PAGES") == "true",
        "目录分页宿主未启用",
    )
    if (
        keys.intersection({"catalog-pages", "catalog-commands", "catalog-writes"})
        or catalog.get("AD_CATALOG_ADMISSION") == "true"
    ):
        require(catalog.get("RECSYS_AUTHZ_MODE") == "enforce", "目录授权未强制")
    if controlled or keys - {"vitals"}:
        require(
            gateway.get("RECSYS_EDGE_CASDOOR") == "true"
            and args.get("VITE_AUTH_MODE") == "oidc",
            "受控能力依赖统一身份",
        )
        require(
            len(
                {
                    svc["environment"].get("RECSYS_INTERNAL_SECRET")
                    for svc in services.values()
                    if "RECSYS_SECURITY_ENABLED" in svc.get("environment", {})
                }
            )
            == 1,
            "内部凭据不一致",
        )
        require(
            all(
                services[name]["environment"].get("RECSYS_SECURITY_ENABLED") == "true"
                for name in ("gateway", "console-api", "rec-engine", "advertiser")
            ),
            "受控能力必须启用安全",
        )
        scopes = {
            services[name]["environment"].get("RECSYS_INTEGRATION_SCOPE", "")
            for name in ("gateway", "console-api", "rec-engine", "advertiser")
        }
        require(
            len(scopes) == 1 and re.fullmatch("[a-zA-Z0-9_-]{1,48}", scopes.pop()),
            "授权范围不一致",
        )
    return probe


def port_guard(mapping, actual):
    require(mapping["host_ip"] == "127.0.0.1", "端口未限制到回环地址")
    host = int(mapping["published"])
    if actual and actual["State"]["Running"]:
        ports = (
            actual["NetworkSettings"]["Ports"].get(str(mapping["target"]) + "/tcp")
            or []
        )
        require(
            [(p["HostIp"], int(p["HostPort"])) for p in ports] == [("127.0.0.1", host)],
            "实际端口绑定不符",
        )
    else:
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", host))


def container_env(entries):
    # Compose 传递未设置的可选键时，Docker inspect 可保留裸键。它与显式空值不同。
    return dict(entry.split("=", 1) for entry in entries if "=" in entry)


def inspect_stack(app, infra, stage):
    probe = switches(app["services"])
    names = set(docker("ps", "-a", "--format", "{{.Names}}").splitlines())
    volume = infra["volumes"]["recsys-pgdata"]["name"]
    require(
        volume == os.getenv("RECSYS_EXPECTED_PG_VOLUME", volume), "外部卷与指定目标不同"
    )
    docker("volume", "inspect", volume)
    expected_id = os.getenv("RECSYS_EXPECTED_PG_SYSTEM_ID")
    # 批量读取，避免繁忙宿主上逐个拉起 CLI 令相邻探针相隔过久。
    targets = {}
    images = {}
    for project in (infra, app):
        for name in INFRA if project is infra else app["services"]:
            spec = project["services"][name]
            cname = spec.get("container_name", project["name"] + "-" + name + "-1")
            if cname in names:
                targets[cname] = name
            elif name == "recsys-postgres":
                require(
                    os.getenv("RECSYS_EXPECTED_PG_VOLUME") and expected_id,
                    "首次接入需明确已有数据卷与数据库标识",
                )
            if stage == "live" or (stage == "infra" and project is infra):
                images[cname] = spec.get("image", "recsys-" + name + ":latest")
    containers = (
        {c["Name"].lstrip("/"): c for c in json.loads(docker("inspect", *targets))}
        if targets
        else {}
    )
    ids = (
        dict(
            zip(
                images,
                docker(
                    "image", "inspect", "-f", "{{.Id}}", *images.values()
                ).splitlines(),
            )
        )
        if images
        else {}
    )
    registered = {}
    for project in (infra, app):
        core = project is infra
        for name in INFRA if core else app["services"]:
            spec = project["services"][name]
            cname = spec.get("container_name", project["name"] + "-" + name + "-1")
            c = containers.get(cname)
            for port in spec.get("ports", []):
                port_guard(port, c)
            if c:
                labels = c["Config"]["Labels"]
                require(
                    labels.get("com.docker.compose.project") == project["name"]
                    and labels.get("com.docker.compose.service") == name,
                    "容器归属不符 " + name,
                )
                if name == "recsys-postgres":
                    require(
                        [
                            m["Name"]
                            for m in c["Mounts"]
                            if m["Destination"] == "/var/lib/postgresql/data"
                        ]
                        == [volume],
                        "现有 PostgreSQL 卷不符",
                    )
                    if c["State"]["Running"]:
                        cluster = docker(
                            "exec",
                            cname,
                            "psql",
                            "-XAt",
                            "-U",
                            spec["environment"]["POSTGRES_USER"],
                            "-d",
                            "postgres",
                            "-c",
                            "select system_identifier from pg_control_system()",
                        )
                        require(
                            not expected_id or cluster == expected_id,
                            "数据库系统标识不符",
                        )
                        print("PostgreSQL", volume, cluster, flush=True)
            if stage == "preflight" or (not core and stage == "infra"):
                continue
            require(c and c["State"]["Running"], name + " 未运行")
            require(
                c["State"].get("Health", {}).get("Status", "healthy") == "healthy",
                name + " 未健康",
            )
            require(
                c["Image"] == ids.get(cname),
                name + " 镜像漂移",
            )
            network = infra["networks"]["dev-infra"]["name"]
            require(
                network in c["NetworkSettings"]["Networks"], name + " 未连接专用网络"
            )
            if core and name == "recsys-redis" and probe:
                check_feature_manifest(cname, probe)
            if core or name == "console":
                continue
            env = container_env(c["Config"]["Env"])
            if name in ("console-api", "rec-engine"):
                wanted = spec["environment"]
                for key in ("RECSYS_CONSOLE_VECTORS_ENABLED", "RECSYS_VECTORS_ENABLED", "RECSYS_VECTORS_RECENT"):
                    require(env.get(key, "false") == wanted.get(key, "false"), name + " 向量开关漂移")
                if app["services"]["console-api"]["environment"].get("RECSYS_CONSOLE_VECTORS_ENABLED") == "true":
                    require("OPENAI_API_KEY" not in env, name + " 不得携带离线向量凭据")
            if name == "rec-engine":
                wanted = spec["environment"]
                require(env.get(ADMISSION, "false") == wanted.get(ADMISSION, "false"), "精排准入开关漂移")
                if probe:
                    for field in (PROBE_FILE, PROBE_SHA, RELEASE, POLICY, "REDIS_HOST", "REDIS_PORT"):
                        require(env.get(field) == wanted.get(field), "精排特征或探针配置漂移")
                    actual = docker("exec", cname, "sha256sum", wanted[PROBE_FILE])
                    require(actual.split()[0] == wanted[PROBE_SHA], "运行中的精排探针漂移")
                for field in (RANK_DIR, RANK_SHA):
                    require(env.get(field) == wanted.get(field), "精排包配置漂移")
                if wanted.get(RANK_DIR):
                    target = wanted[RANK_DIR]
                    require(any(m["Destination"] == target and not m["RW"] for m in c["Mounts"]),
                            "运行中的精排目录未只读挂载")
                    actual = docker("exec", cname, "sha256sum", target + "/manifest.json")
                    require(actual.split()[0] == wanted[RANK_SHA], "运行中的精排清单漂移")
                require(hot_read_settings(env) == hot_read_settings(wanted), "热门召回配置漂移")
                key = "RECSYS_RECALL_BUNDLE_ENABLED"
                require(env.get(key, "false") == wanted.get(key, "false"), "召回发布开关漂移")
                if wanted.get(key) == "true":
                    target = wanted["RECSYS_RECALL_BUNDLE_DIRECTORY"]
                    require(
                        any(m["Destination"] == target and not m["RW"] for m in c["Mounts"]),
                        "运行中的召回目录未只读挂载",
                    )
                    actual = docker("exec", cname, "sha256sum", target + "/manifest.json")
                    require(actual.split()[0] == wanted["RECSYS_RECALL_BUNDLE_SHA256"], "运行中的召回清单漂移")
            require(
                env.get("JAVA_OPTS") == spec["environment"].get("JAVA_OPTS"),
                name + " JVM 参数漂移",
            )
            for key, value in spec["environment"].items():
                if key.startswith(
                    (
                        "RECSYS_CONSOLE_OBSERVATION_",
                "RECSYS_CONSOLE_REGISTRY_",
                "RECSYS_TUNING_HISTORY",
                "RECSYS_CONSOLE_JOBS_",
                        "RECSYS_EXPERIMENT_VERSIONS_",
                        "RECSYS_CONSOLE_EXPERIENCE_",
                        "AD_CATALOG_",
                        "RECSYS_SECURITY_",
                        "RECSYS_EDGE_CASDOOR",
                        "RECSYS_INTEGRATION_SCOPE",
                        "RECSYS_INTERNAL_SECRET",
                        "RECSYS_AUTHZ_MODE",
                        "AD_CVR_DFM_ENABLED",
                        "AD_UPLIFT_",
                        "AD_SERVING_MODE",
                        "RECSYS_RANK_EVIDENCE",
                        "RECSYS_RECALL_INITIALIZECATALOG",
                        "RECSYS_RECALL_BUNDLE_",
                        "DERIVED_PG_",
                        "RECSYS_VECTORS_",
                        "VECTOR_STATUS_",
                        "EMBEDDING_PROVIDER",
                        "NACOS_GROUP",
                        "NACOS_NAMESPACE",
                    )
                ):
                    # 旧镜像未注入关闭态的开关时，遵循对应应用的关闭默认值。
                    fallback = "false" if value in ("true", "false") else ""
                    if key == "RECSYS_CONSOLE_EXPERIENCE_GATEWAYBATCHESPERMINUTE":
                        fallback = "0"
                    if (
                        key.endswith("_TEMPOURL")
                        and spec["environment"].get("RECSYS_CONSOLE_OBSERVATION_TRACES")
                        != "true"
                    ):
                        continue
                    require(
                        env.get(key, fallback) == (value or ""),
                        name + " 配置漂移 " + key,
                    )
            registered[SERVICE.get(name, "recsys-" + name)] = (
                set(n["IPAddress"] for n in c["NetworkSettings"]["Networks"].values()),
                int(env["SERVER_PORT"]),
            )
    return registered


def live(nodes, services):
    gateway = "http://127.0.0.1:" + os.environ["GATEWAY_PORT"]
    nacos = (
        "http://127.0.0.1:" + os.environ["NACOS_PORT"] + "/nacos/v1/ns/instance/list?"
    )
    for name, (ips, port) in nodes.items():
        params = urlencode(
            dict(
                serviceName=name,
                groupName=os.getenv("NACOS_GROUP", "DEFAULT_GROUP"),
                namespaceId=os.getenv("NACOS_NAMESPACE", ""),
            )
        )
        hosts = [h for h in read(nacos + params)["hosts"] if h.get("enabled")]
        require(
            len(hosts) == 1
            and hosts[0]["healthy"]
            and hosts[0]["ip"] in ips
            and hosts[0]["port"] == port,
            "Nacos 接流集合不符 " + name,
        )
    # 仅向本次本机网关提供管理读取凭据，避免向注册中心传递。
    token = os.getenv("RECSYS_PROBE_TOKEN")
    if not token:
        require(services["gateway"]["environment"].get("RECSYS_EDGE_CASDOOR") != "true",
                "OIDC 健康核验需要 RECSYS_PROBE_TOKEN")
        token = read(Request(gateway + "/api/auth/login", data=b'{"username":"admin","password":"admin"}',
                             headers={"Content-Type": "application/json"}))["token"]

    def management(path):
        return read(Request(gateway + path, headers={"Authorization": "Bearer " + token}))

    up = {
        s["service"]
        for s in management("/api/console/system/health")
        if s["kind"] == "app" and s["status"] == "UP"
    }
    require(up == set(nodes), "网关健康集合不匹配")
    require(
        isinstance(management("/api/console/items?ids=1"), list), "标题接口响应异常"
    )
    print("就绪", *sorted(up))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("stage", choices=("preflight", "infra", "live"))
    for key in ("infra", "env", "app"):
        parser.add_argument("--" + key, required=True)
    args = parser.parse_args()
    app, infra = configs(args)
    deadline = time.monotonic() + int(os.getenv("RECSYS_START_TIMEOUT", "240"))
    while True:
        try:
            nodes = inspect_stack(app, infra, args.stage)
            if args.stage == "live":
                live(nodes, app["services"])
            return
        except (ValueError, OSError, subprocess.SubprocessError) as exc:
            if args.stage != "live" or time.monotonic() >= deadline:
                raise
            if not getattr(args, "reported", False):
                print(
                    time.strftime("%FT%T"),
                    str(exc)
                    if isinstance(exc, DeploymentError)
                    else type(exc).__name__,
                    file=sys.stderr,
                )
                args.reported = True
            time.sleep(3)


if __name__ == "__main__":
    try:
        main()
    except Exception as exc:
        # 未经审查的命令、网络响应与 JSON 可能含凭据，错误只公开本脚本诊断。
        print(
            "部署检查失败",
            str(exc) if isinstance(exc, DeploymentError) else type(exc).__name__,
            file=sys.stderr,
        )
        sys.exit(1)
