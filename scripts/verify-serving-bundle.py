#!/usr/bin/env python3
"""在最终 Boot JAR 的真实依赖中运行引擎五维排序探针，拒绝未实际执行的检查。"""
import argparse
import base64
import hashlib
import json
from pathlib import Path
import re
import subprocess
import tempfile
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
RANK = ROOT / "recsys-rank"
SUITE = "com.recsys.rank.ServingBundleTest"


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def fixture(root):
    """隔离契约夹具，绝不写入源码资源或业务挂载目录。"""
    model = root / "model"
    model.mkdir()
    raw = (RANK / "src/test/resources/ctr-probe.base64").read_bytes().strip()
    (model / "model.onnx").write_bytes(base64.b64decode(raw, validate=True))
    order = RANK / "src/main/resources/model/feature_order.json"
    (model / order.name).write_bytes(order.read_bytes())
    files = [{"path": p.relative_to(root).as_posix(), "sha256": sha(p)}
             for p in sorted(model.iterdir())]
    manifest = {"schemaVersion": 1, "scope": "isolated", "host": "rec-engine",
                "bundleId": "ci-probe", "featureVersion": "dense-v5", "datasetId": "fixture",
                "vectorVersion": "none", "codeRevision": "ci",
                "strategies": [{"code": "onnx", "required": True, "files": files, "probeRef": "matmul"}]}
    path = root / "manifest.json"
    path.write_text(json.dumps(manifest), encoding="utf-8")
    return sha(path)


def probe(jar, directory, digest):
    if not re.fullmatch("[a-f0-9]{64}", digest):
        raise SystemExit("必须提供独立批准的清单摘要")
    run = subprocess.run([
        "java", "-Dloader.main=com.recsys.rank.ServingBundleProbe", "-cp", str(jar),
        "org.springframework.boot.loader.launch.PropertiesLauncher", str(directory), digest
    ], capture_output=True, text=True, timeout=90)
    marker = re.findall(r"^READY onnx ([a-f0-9]{64})$", run.stdout, re.MULTILINE)
    if run.returncode or len(marker) != 1:
        raise SystemExit("最终引擎包校验失败，检查启动类、制品目录、摘要与推理契约")
    print(f"READY onnx {marker[0]} manifest={digest}")
    return marker[0]


def check_report():
    # CI 先 clean verify，禁止复用之前构建的报告。
    path = RANK / "target/surefire-reports" / f"TEST-{SUITE}.xml"
    suite = ET.parse(path).getroot()
    cases = suite.findall("testcase")
    if (suite.get("name") != SUITE or len(cases) != int(suite.get("tests", "-1"))
            or any(suite.get(key) != "0" for key in ("errors", "failures", "skipped"))
            or any(c.find(tag) is not None for c in cases for tag in ("error", "failure", "skipped"))
            or "servesExperimentWithoutEnablingCollection" not in {c.get("name") for c in cases}):
        raise SystemExit("排序制品必测用例缺失、失败或跳过")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, required=True)
    source = parser.add_mutually_exclusive_group(required=True)
    source.add_argument("--ci-fixture", action="store_true")
    source.add_argument("--directory", type=Path)
    parser.add_argument("--sha256")
    args = parser.parse_args()
    if args.ci_fixture:
        if args.sha256 is not None:
            parser.error("隔离夹具不能代替指定制品")
        check_report()
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            actual = probe(args.jar, root, fixture(root))
            if actual != sha(root / "model/model.onnx"):
                raise SystemExit("最终包实际加载模型不符")
        print("仅验证隔离夹具，业务模型仍须按发布摘要验证")
    else:
        if not args.sha256:
            parser.error("指定制品必须附 --sha256")
        probe(args.jar, args.directory.absolute(), args.sha256)


if __name__ == "__main__":
    main()
