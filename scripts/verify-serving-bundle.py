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
REQUIRED = {
    "com.recsys.rank.ServingBundleTest": {
        "servesExperimentWithoutEnablingCollection", "rejectsInvalidRuntimeContracts",
        "rejectsReplacedFilesEvenWithValidLegacyModel", "missingFileAndSymlinkAreRejected",
        "rejectsUntrustedManifestAndDuplicateKeys"},
    "com.recsys.rank.RankEvidenceTest": {"pilotServesBothArmsWhenModelAvailable", "pilotFallbackRetainsRequestedArm"}
}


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


def probe(jar, directory, digest, image=None):
    if not re.fullmatch("[a-f0-9]{64}", digest):
        raise SystemExit("必须提供独立批准的清单摘要")
    command, archive, mounted = ["java"], str(jar), str(directory)
    if image:
        # 只验证刚构建的本地镜像 ID。沿用镜像默认账户，禁网、根目录只读，不把模型复制进镜像。
        if not re.fullmatch(r"sha256:[0-9a-f]{64}", image) or "," in mounted or directory.is_symlink():
            raise SystemExit("必须指定本地镜像 ID 和规范只读目录")
        meta = json.loads(subprocess.check_output(["docker", "image", "inspect", image], timeout=20))[0]
        if meta["Id"] != image or meta["Config"]["User"].split(":")[0] not in ("1001", "appuser"):
            raise SystemExit("镜像身份或运行用户不符合要求")
        archive, mounted = "/app/app.jar", "/opt/recsys/rank"
        command = ["docker", "run", "--rm", "--pull=never", "--network=none", "--read-only",
                   "--cap-drop=ALL", "--security-opt=no-new-privileges", "--memory=1536m",
                   "--tmpfs", "/tmp:rw,exec,nosuid,nodev,mode=1777,size=512m",
                   "--mount", f"type=bind,source={directory},target={mounted},readonly",
                   "--entrypoint", "java", image]
    run = subprocess.run(command + [
        "-Dloader.main=com.recsys.rank.ServingBundleProbe", "-cp", archive,
        "org.springframework.boot.loader.launch.PropertiesLauncher", mounted, digest
    ], capture_output=True, text=True, timeout=90)
    marker = re.findall(r"^READY onnx ([a-f0-9]{64})$", run.stdout, re.MULTILINE)
    if run.returncode or len(marker) != 1:
        raise SystemExit("最终引擎包校验失败，检查启动类、制品目录、摘要与推理契约")
    print(f"READY onnx {marker[0]} manifest={digest}")
    return marker[0]


def check_report(started=None):
    # CI 先 clean verify，禁止复用之前构建的报告。
    for name, required in REQUIRED.items():
        path = RANK / "target/surefire-reports" / f"TEST-{name}.xml"
        if not path.is_file() or path.is_symlink() or (started and path.stat().st_mtime_ns <= started.stat().st_mtime_ns):
            raise SystemExit("缺少本次构建的新测试报告")
        suite = ET.parse(path).getroot()
        cases = suite.findall("testcase")
        names = {c.get("name", "").partition("(")[0] for c in cases if c.get("classname") == name}
        if (suite.get("name") != name or len(cases) != int(suite.get("tests", "-1"))
                or any(suite.get(key) != "0" for key in ("errors", "failures", "skipped"))
                or any(c.find(tag) is not None for c in cases for tag in ("error", "failure", "skipped"))
                or not required.issubset(names)):
            raise SystemExit("排序制品必测用例缺失、失败或跳过")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    runtime = parser.add_mutually_exclusive_group(required=True)
    runtime.add_argument("--jar", type=Path)
    runtime.add_argument("--image", help="仅接受已构建的 sha256 镜像 ID")
    parser.add_argument("--build-start", type=Path, help="编译前创建的标记，要求更新的零跳过报告")
    source = parser.add_mutually_exclusive_group(required=True)
    source.add_argument("--ci-fixture", action="store_true")
    source.add_argument("--directory", type=Path)
    parser.add_argument("--sha256")
    args = parser.parse_args()
    if args.ci_fixture or args.build_start:
        check_report(args.build_start)
    if args.ci_fixture:
        if args.sha256 is not None:
            parser.error("隔离夹具不能代替指定制品")
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            digest = fixture(root)
            if args.image:
                # 夹具不含业务数据，允许容器内的非 root 用户读取，业务目录权限由部署方给定。
                root.chmod(0o755)
            actual = probe(args.jar, root, digest, args.image)
            if actual != sha(root / "model/model.onnx"):
                raise SystemExit("最终包实际加载模型不符")
        print("仅验证隔离夹具，业务模型仍须按发布摘要验证")
    else:
        if not args.sha256:
            parser.error("指定制品必须附 --sha256")
        probe(args.jar, args.directory.absolute(), args.sha256, args.image)


if __name__ == "__main__":
    main()
