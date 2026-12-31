"""验证错误配置在启动容器前被拒绝。"""

import hashlib
import json
import runpy
import tempfile
import socket
import unittest
from pathlib import Path

guard = runpy.run_path(str(Path(__file__).with_name("check-runtime-config.py")))
check = guard["switches"]
Rejected = guard["DeploymentError"]


class DeploymentTest(unittest.TestCase):
    def setUp(self):
        self.services = {
            k: {"environment": {}}
            for k in ("console-api", "rec-engine", "gateway", "advertiser")
        }
        self.args = {"VITE_EXPERIENCE_SAMPLE_RATE": "0", "VITE_AUTH_MODE": "legacy"}
        self.services["console"] = {"build": {"args": self.args}}

    def test_closed(self):
        check(self.services)

    def test_write_dependencies(self):
        for key in ("incident-actions", "catalog-writes", "experiment-commands", "job-commands"):
            self.args["VITE_CONSOLE_FEATURES"] = key
            with self.assertRaisesRegex(Rejected, "缺少"):
                check(self.services)

    def test_release_controls_require_proof_and_scoped_inbox(self):
        self.args["VITE_CONSOLE_FEATURES"] = "readiness"
        with self.assertRaisesRegex(Rejected, "模型执行准入"):
            check(self.services)
        self.args["VITE_CONSOLE_FEATURES"] = ""
        env = self.services["console-api"]["environment"]
        env.update(RECSYS_CONSOLE_JOBS_COMMANDS="true")
        with self.assertRaisesRegex(Rejected, "运行查询"):
            check(self.services)
        env.update(RECSYS_CONSOLE_JOBS_ENABLED="true")
        with self.assertRaisesRegex(Rejected, "独立任务投影"):
            check(self.services)

    def test_sampling(self):
        for rate in ("0.1", "NaN", "2", "-1"):
            self.args["VITE_EXPERIENCE_SAMPLE_RATE"] = rate
            with self.assertRaises(Rejected):
                check(self.services)
        self.args.update(
            VITE_EXPERIENCE_SAMPLE_RATE="0.1", VITE_CONSOLE_FEATURES="experience-send"
        )
        with self.assertRaisesRegex(Rejected, "批准构建"):
            check(self.services)

    def test_catalog_split(self):
        self.services["advertiser"]["environment"]["AD_CATALOG_ADMISSION"] = "true"
        with self.assertRaisesRegex(Rejected, "目录节点"):
            check(self.services)

    def test_insecure_backend(self):
        self.services["console-api"]["environment"][
            "RECSYS_CONSOLE_OBSERVATION_ACTIONS"
        ] = "true"
        with self.assertRaises(Rejected):
            check(self.services)

    def test_read_only_scope(self):
        self.args.update(VITE_CONSOLE_FEATURES="series", VITE_AUTH_MODE="oidc")
        for svc in self.services.values():
            if "environment" in svc:
                svc["environment"].update(
                    RECSYS_SECURITY_ENABLED="true",
                    RECSYS_INTERNAL_SECRET="x" * 40,
                    RECSYS_INTEGRATION_SCOPE="test",
                )
        self.services["gateway"]["environment"]["RECSYS_EDGE_CASDOOR"] = "true"
        self.services["console-api"]["environment"][
            "RECSYS_CONSOLE_OBSERVATION_SERIES"
        ] = "true"
        check(self.services)
        self.services["advertiser"]["environment"]["RECSYS_INTEGRATION_SCOPE"] = (
            "another"
        )
        with self.assertRaisesRegex(Rejected, "授权范围"):
            check(self.services)

    def test_model_supplier(self):
        engine = self.services["rec-engine"]["environment"]
        engine["AD_CVR_DFM_ENABLED"] = "true"
        with self.assertRaisesRegex(Rejected, "非接流宿主"):
            check(self.services)
        engine["AD_SERVING_MODE"] = "in-process"
        with self.assertRaisesRegex(Rejected, "摘要"):
            check(self.services)

    def test_rank_bundle_is_independent_and_pinned(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "model").mkdir()
            files = []
            for name in ("model/model.onnx", "model/feature_order.json"):
                (root / name).write_bytes(name.encode())
                files.append(dict(path=name, sha256=hashlib.sha256(name.encode()).hexdigest()))
            engine = self.services["rec-engine"]
            bind = dict(type="bind", source=directory, target="/rank")
            engine["volumes"] = [dict(type="bind", target="/recall", read_only=True), bind]
            env = engine["environment"]
            env["RECSYS_RANK_ONNXBUNDLEDIR"] = "/rank"

            def write_manifest(entries):
                raw = json.dumps(dict(schemaVersion=1, host="rec-engine", scope="local", datasetId="v1", strategies=[
                    dict(code="onnx", required=True, files=entries)
                ])).encode()
                (root / "manifest.json").write_bytes(raw)
                env["RECSYS_RANK_ONNXBUNDLESHA256"] = hashlib.sha256(raw).hexdigest()

            write_manifest(files)
            with self.assertRaisesRegex(Rejected, "只读"):
                check(self.services)
            bind["read_only"] = True
            check(self.services)
            guard["check_rank_bundle"](engine, {"scope": "local", "datasetId": "v1"})
            for scope, dataset in (("other", "v1"), ("local", "v2")):
                with self.assertRaisesRegex(Rejected, "数据集"):
                    guard["check_rank_bundle"](engine, {"scope": scope, "datasetId": dataset})
            env["RECSYS_RANK_ONNXBUNDLESHA256"] = "0" * 64
            with self.assertRaisesRegex(Rejected, "摘要"):
                check(self.services)
            write_manifest(files + files[:1])
            with self.assertRaisesRegex(Rejected, "集合"):
                check(self.services)
            write_manifest(files)
            (root / "model/model.onnx").write_bytes(b"changed")
            with self.assertRaisesRegex(Rejected, "摘要"):
                check(self.services)

    def test_recall_bundle_requires_immutable_matching_files(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            names = ("user_tower.onnx", "tower_schema.json", "mind_user.onnx", "mind_schema.json",
                     "mind_item_vocab.csv", "tiger.onnx", "tiger_schema.json", "lightgcn_schema.json")
            for name in names:
                (root / name).write_bytes(b"content")
            manifest = json.dumps({
                "host": "rec-engine", "schemaVersion": 1,
                "files": {n: hashlib.sha256(b"content").hexdigest() for n in names},
            }).encode()
            (root / "manifest.json").write_bytes(manifest)
            engine = self.services["rec-engine"]
            engine["environment"].update(
                RECSYS_RECALL_BUNDLE_ENABLED="true", RECSYS_RECALL_BUNDLE_DIRECTORY="/recall",
                RECSYS_RECALL_BUNDLE_SHA256=hashlib.sha256(manifest).hexdigest(),
            )
            bind = dict(type="bind", source=directory, target="/recall")
            engine["volumes"] = [bind]
            with self.assertRaisesRegex(Rejected, "只读"):
                check(self.services)
            bind["read_only"] = True
            check(self.services)
            (root / "tiger.onnx").write_bytes(b"other")
            with self.assertRaisesRegex(Rejected, "摘要不符"):
                check(self.services)
            (root / "tiger.onnx").unlink()
            with self.assertRaisesRegex(Rejected, "不可用"):
                check(self.services)

    def test_optional_environment(self):
        self.assertEqual(
            guard["container_env"](["UNSET", "EMPTY=", "JAVA_OPTS=-Xmx1g -Da=b"]),
            {"EMPTY": "", "JAVA_OPTS": "-Xmx1g -Da=b"},
        )

    def test_port(self):
        with self.assertRaises(Rejected):
            guard["port_guard"]({"host_ip": "0.0.0.0"}, None)
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", 0))
            with self.assertRaises(OSError):
                guard["port_guard"](
                    {"host_ip": "127.0.0.1", "published": sock.getsockname()[1]}, None
                )


if __name__ == "__main__":
    unittest.main()
