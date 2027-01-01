"""验证错误配置在启动容器前被拒绝。"""

import hashlib
import json
import runpy
import tempfile
import socket
import subprocess
import unittest
from unittest.mock import Mock, patch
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

    def test_container_passes_job_arguments_unchanged(self):
        # 执行实际入口命令，只记录传给 JVM 的参数，不启动应用或访问数据库。
        dockerfile = Path(__file__).resolve().parents[1] / "docker/Dockerfile"
        entry, = [json.loads(line.removeprefix("ENTRYPOINT ")) for line in dockerfile.read_text().splitlines()
                  if line.startswith("ENTRYPOINT ")]
        with tempfile.TemporaryDirectory() as directory:
            java = Path(directory, "java")
            java.write_text("#!/bin/sh\nprintf '%s\\n' \"$@\"\n")
            java.chmod(0o700)
            env = {"PATH": directory + ":/usr/bin:/bin", "JAVA_OPTS": "-Xmx512m -XX:ActiveProcessorCount=2"}
            for args in ([], ["--job=dataset-features", "--scope=s", "--indexes=cf-idf"],
                         ["--job=dataset-preflight", "--recsys.offline.movielens-path=/input/movie files"]):
                actual = subprocess.check_output([*entry, *args], env=env, text=True, timeout=5)
                self.assertEqual(actual.splitlines(), [*env["JAVA_OPTS"].split(), "-jar", "/app/app.jar", *args])

    def test_catalog_vector_status_is_pinned_and_read_only(self):
        engine = dict(RECSYS_VECTORS_ENABLED="true", RECSYS_VECTORS_VERSION="a"*64,
                      RECSYS_VECTORS_SCOPE="lab", RECSYS_VECTORS_DATASET="b"*64,
                      DERIVED_PG_DB="lab", DERIVED_PG_USER="reader", EMBEDDING_PROVIDER="none")
        console = dict(RECSYS_CONSOLE_VECTORS_ENABLED="true", RECSYS_VECTORS_VERSION="a"*64,
                       VECTOR_STATUS_USER="status", VECTOR_STATUS_PASSWORD_FILE="/run/secrets/status",
                       VECTOR_STATUS_JDBC_URL="jdbc:postgresql://recsys-postgres:5432/lab")
        recall = dict(scope="lab", datasetId="b"*64)
        validate = guard["check_vector_status"]
        validate(engine, console, recall)
        live = {**engine, "RECSYS_VECTORS_RECENT": "true", "RECSYS_VECTORS_SCOPE": "local48"}
        public = {**recall, "scope": "local48"}
        validate(live, console, public)
        for invalid in ({"RECSYS_PERSONAL_ENABLED": "true"}, {"RECSYS_VECTORS_RECENT": "yes"},
                        {"RECSYS_VECTORS_SCOPE": "other"}):
            with self.assertRaises(Rejected):
                validate({**live, **invalid}, console, public)
        for key, value in (("OPENAI_API_KEY", "test"), ("VECTOR_STATUS_USER", "reader"),
                           ("VECTOR_STATUS_JDBC_URL", "other"), ("RECSYS_VECTORS_VERSION", "c"*64)):
            with self.assertRaises(Rejected):
                validate(engine, {**console, key: value}, recall)
        with self.assertRaises(Rejected):
            validate(engine, console, {**recall, "scope": "other"})

    def test_closed(self):
        check(self.services)

    def test_write_dependencies(self):
        for key in ("operation-writes","incident-actions", "registry-writes", "catalog-writes", "experiment-commands", "job-commands"):
            self.args["VITE_CONSOLE_FEATURES"] = key
            with self.assertRaisesRegex(Rejected, "缺少"):
                check(self.services)

    def test_registry_commands_require_registry(self):
        env = self.services["console-api"]["environment"]
        env["RECSYS_CONSOLE_REGISTRY_COMMANDS"] = "true"
        with self.assertRaisesRegex(Rejected, "版本命令"):
            check(self.services)
        self.args["VITE_CONSOLE_FEATURES"] = "registry"
        with self.assertRaisesRegex(Rejected, "registry 宿主"):
            check(self.services)

    def test_tuning_needs_protected_engine_and_scope(self):
        self.args["VITE_CONSOLE_FEATURES"] = "tuning-history"
        engine = self.services["rec-engine"]["environment"]
        with self.assertRaisesRegex(Rejected, "热配置回读"):
            check(self.services)
        self.args["VITE_AUTH_MODE"] = "oidc"
        for svc in self.services.values():
            if "environment" in svc:
                svc["environment"].update(RECSYS_SECURITY_ENABLED="true",
                    RECSYS_INTERNAL_SECRET="x" * 40, RECSYS_INTEGRATION_SCOPE="lab")
        self.services["gateway"]["environment"]["RECSYS_EDGE_CASDOOR"] = "true"
        engine["RECSYS_TUNING_HISTORY"] = "true"
        check(self.services)

    def test_operations_need_scope_and_write_permission(self):
        engine = self.services["rec-engine"]["environment"]
        self.args["VITE_CONSOLE_FEATURES"] = "operations,operation-writes"
        with self.assertRaisesRegex(Rejected, "运营演练"):
            check(self.services)
        engine.update(RECSYS_OPERATIONS_ENABLED="true", RECSYS_SECURITY_ENABLED="true",
                      RECSYS_INTERNAL_SECRET="isolated", RECSYS_INTEGRATION_SCOPE="lab")
        with self.assertRaisesRegex(Rejected, "未允许写入"):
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

    def test_stop_preserves_reads(self):
        for feature in ("catalog-commands", "experiment-versions"):
            self.args["VITE_CONSOLE_FEATURES"] = feature
            with self.assertRaisesRegex(Rejected, "停写仍需"):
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

    def test_pinned_feature_manifest(self):
        verify = guard["check_feature_manifest"]
        probe = dict(release="local:00000000-0000-0000-0000-000000000001", dataset="a" * 64)
        for version, counts, hashes in (("v2", 5, 1), ("v3", 11, 1), ("v4", 12, 3)):
            raw = "|".join([version, probe["dataset"]] + ["1"] * 4 + ["37"] + ["1"] * (counts - 5) + ["b" * 64] * hashes)
            probe["featureDigest"] = hashlib.sha256(raw.encode()).hexdigest()
            for value, ttl in ((raw, "10"), (None, "-2"), (raw, "-1"), (raw, "0"),
                               (raw + " ", "10"), (raw.replace("b", "c"), "10")):
                docker = Mock(side_effect=[json.dumps(value), "37", "10", ttl])
                with patch.dict(verify.__globals__, docker=docker):
                    if value == raw and ttl == "10":
                        verify("cache", probe)
                    else:
                        with self.assertRaises(Rejected):
                            verify("cache", probe)
                prefix = "rec:" + probe["release"] + ":"
                self.assertTrue(all(c.args[-1] == prefix + ("recall:hot" if i in (1, 2) else "manifest")
                                    for i, c in enumerate(docker.call_args_list)))
            for count, ttl in (("0", "-2"), ("36", "10"), ("38", "10"), ("WRONGTYPE", "10"),
                               ("37", "9"), ("37", "-1"), ("37", "0"), ("37", "-2")):
                docker = Mock(side_effect=[json.dumps(raw), count, ttl, "10"])
                with patch.dict(verify.__globals__, docker=docker), self.assertRaisesRegex(Rejected, "热门榜"):
                    verify("cache", probe)

    def test_admission_requires_matching_probe(self):
        verify = guard["check_rank_bundle"]
        env = dict(RECSYS_EXPERIMENT_VERSIONS_MODEL_ADMISSION="true")
        service = dict(environment=env)
        with self.assertRaisesRegex(Rejected, "只读模型包"):
            verify(service, None)
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "model").mkdir()

            def write(name, obj):
                raw = json.dumps(obj).encode()
                (root / name).write_bytes(raw)
                return hashlib.sha256(raw).hexdigest()

            files = [dict(path=n, sha256=write(n, {})) for n in ("model/model.onnx", "model/feature_order.json")]
            manifest = dict(schemaVersion=1, host="rec-engine", scope="local", datasetId="a" * 64,
                            featureVersion="dense-v5", strategies=[dict(code="onnx", required=True,
                                                                    files=files, probeRef="csv")])
            service["volumes"] = [dict(type="bind", source=directory, target="/rank", read_only=True)]
            env.update(RECSYS_RANK_ONNXBUNDLEDIR="/rank", REDIS_HOST="recsys-redis",
                       RECSYS_RANK_ONNXBUNDLESHA256=write("manifest.json", manifest),
                       RECSYS_RANK_PROBE_FILE="/rank/probe.json", RECSYS_FEEDBACK_POLICY="v2",
                       RECSYS_INTEGRATION_SCOPE="local", RECSYS_EXPERIMENT_VERSIONS_ENABLED="true",
                       RECSYS_FEATURE_RELEASE="local:00000000-0000-0000-0000-000000000001")
            probe = dict(schemaVersion=1, scope="local", release=env["RECSYS_FEATURE_RELEASE"],
                         dataset="a" * 64, manifest=env["RECSYS_RANK_ONNXBUNDLESHA256"],
                         featureDigest="b" * 64, artifact=files[0]["sha256"], probeRef="csv")
            env["RECSYS_RANK_PROBE_SHA256"] = write("probe.json", probe)
            self.assertEqual(verify(service, None), probe)
            for key in ("scope", "release", "manifest", "artifact", "dataset", "probeRef"):
                env["RECSYS_RANK_PROBE_SHA256"] = write("probe.json", dict(probe, **{key: "c" * 64}))
                with self.assertRaises(Rejected):
                    verify(service, None)
            write("probe.json", probe)
            with self.assertRaisesRegex(Rejected, "摘要"):
                verify(service, None)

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
            engine["environment"]["RECSYS_RECALL_BUNDLE_WARMUP"] = "true"
            check(self.services)
            (root / "tiger.onnx").write_bytes(b"other")
            with self.assertRaisesRegex(Rejected, "摘要不符"):
                check(self.services)
            (root / "tiger.onnx").unlink()
            with self.assertRaisesRegex(Rejected, "不可用"):
                check(self.services)

    def test_warmup_requires_bundle_and_explicit_boolean(self):
        env = self.services["rec-engine"]["environment"]
        for value in ("true", "yes", "1"):
            env["RECSYS_RECALL_BUNDLE_WARMUP"] = value
            with self.assertRaisesRegex(Rejected, "召回预热"):
                check(self.services)

    def test_hot_read_settings_require_bounded_parallel_refresh(self):
        env = self.services["rec-engine"]["environment"]
        prefix = "RECSYS_RECALL_CACHEBUDGET_"
        defaults = guard["hot_read_settings"]({})
        env.update({prefix + "SHAREHOT": "true", prefix + "TIMEDREFRESH": "true",
                    prefix + "REFRESHAHEADMS": "600", prefix + "REJECTUNAVAILABLEFEED": "true"})
        check(self.services)
        self.assertNotEqual(defaults, guard["hot_read_settings"](env))
        for key, value in (("RECSYS_RECALL_PARALLEL_ENABLED", "false"), (prefix + "SHAREHOT", "false"),
                           (prefix + "REFRESHAHEADMS", "0"), (prefix + "REFRESHAHEADMS", "1000"),
                           (prefix + "SNAPSHOTTTLMS", "1001"), (prefix + "TIMEDREFRESH", "yes")):
            with patch.dict(env, {key: value}), self.assertRaisesRegex(Rejected, "热门召回"):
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
