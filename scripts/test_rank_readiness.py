"""本机准入诊断的隔离测试，不访问 Docker 或数据库。"""
import io
import hashlib
import tempfile
from pathlib import Path
import json
import unittest
from contextlib import redirect_stdout
from unittest.mock import patch

import check_rank_readiness as audit


class RankReadinessTest(unittest.TestCase):
    def setUp(self):
        self.release = "scope:12345678-1234-1234-1234-123456789012"
        self.engine = {
            "RECSYS_SECURITY_ENABLED": "true", audit.SCOPE: "scope", audit.INSTANCE: "member-1", audit.VERSIONS: "true",
            audit.guard["ADMISSION"]: "true", audit.guard["POLICY"]: "v2",
            audit.guard["RANK_DIR"]: "/rank", audit.guard["RANK_SHA"]: "a" * 64,
            audit.guard["PROBE_FILE"]: "/rank/probe.json", audit.guard["PROBE_SHA"]: "b" * 64,
            audit.guard["RELEASE"]: self.release, "REDIS_HOST": "recsys-redis",
        }
        self.gateway = {
            audit.SCOPE: "scope", audit.VERSIONS: "true", "RECSYS_EDGE_CASDOOR": "true",
            "RECSYS_SECURITY_ENABLED": "true",
        }
        self.image = "sha256:" + "1" * 64
        self.active = self.release
        self.calls = []

    def docker(self, *args):
        self.calls.append(args)
        if args[:2] == ("exec", "engine-id"):
            return self.metrics
        if args[0] == "exec":
            return json.dumps(self.active)
        if args[0] == "image":
            return json.dumps([{"Id": self.image, "Config": {"Labels": {audit.REVISION: "2" * 40}}}])
        name = args[2]
        if name == "dev-infra-recsys-redis-1":
            project, service, env = "dev-infra", "recsys-redis", {}
        else:
            project, service = "recsys", name.removeprefix("recsys-")
            env = self.engine if service == "rec-engine" else self.gateway
        labels = {"com.docker.compose.project": project, "com.docker.compose.service": service,
                  audit.REVISION: "2" * 40}
        return json.dumps([{"Id": "engine-id", "Config": {"Labels": labels, "Env": [f"{k}={v}" for k, v in env.items()]},
                            "Image": "sha256:" + "1" * 64, "State": {"Running": True}, "Mounts": []}])

    def run_audit(self, fail=False, runtime=False):
        out = io.StringIO()
        checks = {"check_recall_bundle": lambda spec: {"scope": "scope"},
                  "check_rank_bundle": lambda spec, recall: {"release": self.release}}

        def verify(container, probe):
            self.fixed = probe["release"]
            if fail:
                raise audit.guard["DeploymentError"]("SECRET-MARKER")

        checks["check_feature_manifest"] = verify
        with patch.object(audit, "docker", self.docker), patch.dict(audit.guard, checks), \
                patch.object(audit, "check_origin", return_value=True), redirect_stdout(out):
            result = audit.main(["--runtime"] if runtime else [])
        return result, out.getvalue()

    def test_process_snapshot_separates_requested_and_served(self):
        self.metrics = ('recsys_rank_total{served="onnx",requested="onnx",reason="ok"} 1.2E1\n'
                        'recsys_rank_total{reason="ok",requested="v1",served="rule",} 99.0')
        code, text = self.run_audit(runtime=True)
        self.assertEqual(0, code)
        self.assertIn("ONNX 请求 12，实际服务 12", text)
        self.metrics += '\nrecsys_recommend_empty_total{stage="recall",} 4.0'
        code, text = self.run_audit(runtime=True)
        self.assertEqual(1, code)
        self.assertIn("空召回 4", text)
        self.metrics = self.metrics.splitlines()[0] + '\nrecsys_rank_total{reason="not_ready",requested="onnx",served="rule",} 2.0'
        code, text = self.run_audit(runtime=True)
        self.assertEqual(1, code)
        self.assertIn("ONNX 请求 14，实际服务 12", text)
        self.assertIn("not_ready 2", text)
        self.assertEqual(0, self.run_audit()[0])

    def test_timeout_is_a_hint_but_dual_failure_cannot_pass_as_no_empty_pages(self):
        self.metrics = ('recsys_rank_total{requested="onnx",reason="ok",served="onnx"} 5\n'
                        'recsys_recall_hot_failure_total{reason="wait_timeout",source="redis",} 4.0\n'
                        'recsys_recall_requests_total{outcome="results"} 5.0\n'
                        'recsys_recall_execution_total{outcome="timeout",} 7.0')
        code, text = self.run_audit(runtime=True)
        self.assertEqual(0, code)
        self.assertIn("热门读取 redis wait_timeout 4", text)
        self.assertIn("召回请求 results 5", text)
        self.metrics += '\nrecsys_recall_execution_total{outcome="feed_fallback_unavailable"} 2'
        code, text = self.run_audit(runtime=True)
        self.assertEqual(1, code)
        self.assertIn("双路兜底不可用 2", text)

    def test_runtime_without_reliable_samples_is_unverified(self):
        good = 'recsys_rank_total{reason="ok",requested="onnx",served="onnx"} '
        for invalid in ("", good + "0", good + "NaN", good + "0.5", good + "1\n" + good + "1",
                        good + '1\nrecsys_rank_total{reason="SECRET-MARKER"} 1'):
            self.metrics = invalid
            code, text = self.run_audit(runtime=True)
            self.assertEqual(2, code)
            self.assertNotIn("SECRET-MARKER", text)

    def test_window_excludes_history_and_exposure_and_rejects_resets(self):
        start = 'process_start_time_seconds 1.7E9\n'
        history = 'recsys_rank_total{requested="onnx",served="rule",reason="not_ready"} 7\n'
        model = 'recsys_rank_total{requested="onnx",served="onnx",reason="ok"} '
        pages = 'recsys_recommend_duration_seconds_count{rank="onnx",outcome="ok",cold="false"} '
        cache = 'recsys_recommend_duration_seconds_count{rank="na",outcome="cache",cold="false"} 3\n'
        first = start + history + model + '5\n' + pages + '12'
        last = start + history + model + '7\n' + cache + pages + '14\nrecsys_exposure_total{rank="onnx"} 500'
        rows = audit.window_rows(first, last)
        self.assertIn(('通过', '同窗 ONNX 已完成决策 2，实际服务 2，回退或异常 0'), rows)
        self.assertIn(('线索', '同窗编排请求 5，排序完成 2，缓存直接返回 3，编排异常 0'), rows)
        self.assertEqual('未核实', audit.window_rows(first, first)[0][0])
        for invalid in (last.replace(start, ''), last.replace(start, start * 2), last.replace('1.7E9','1.8E9'),
                        last.replace(history,''), last.replace(history, history.replace('7','6'))):
            with self.assertRaises(ValueError):
                audit.window_rows(first, invalid)
        # 排序抛错时可能没有 recsys_rank_total，不能从累计成功数推导采用率。
        error = 'recsys_recommend_duration_seconds_count{rank="onnx",outcome="error",cold="false"} 1'
        self.assertEqual("未核实", audit.window_rows(first, last + '\n' + error)[0][0])
        self.assertEqual("未核实", audit.window_rows(first, last.replace(pages + '14', pages + '15'))[0][0])

    def test_window_pins_container_and_rejects_same_name_replacement(self):
        engine = {"Id": "before", "Image": "build", "State": {"StartedAt": "t1"}}
        first = "process_start_time_seconds 1000\n"
        last = (first + 'recsys_rank_total{requested="onnx",served="rule",reason="empty"} 2\n'
                'recsys_recommend_duration_seconds_count{rank="onnx",outcome="ok",cold="true"} 2')
        with patch.object(audit.time, "sleep"), patch.object(audit, "inspect_service") as inspect, \
                patch.object(audit, "docker", side_effect=[first, last] * 3) as read:
            inspect.return_value = engine
            self.assertEqual("缺口", audit.sample_engine(engine, 1)[0][0])
            for change in ({"Id": "after"}, {"State": {"StartedAt": "t2"}}):
                inspect.return_value = {**engine, **change}
                with self.assertRaises(ValueError):
                    audit.sample_engine(engine, 1)
            self.assertTrue(all(call.args[:2] == ("exec", "before") for call in read.call_args_list))

    def test_lists_gaps_even_when_inputs_missing(self):
        self.engine = {"RECSYS_INTERNAL_SECRET": "SECRET-MARKER"}
        self.active = None
        code, text = self.run_audit()
        self.assertEqual(1, code)
        for part in ("授权范围", "成员标识", "模型准入", "精排目录", "探针", "固定特征代", "无指针"):
            self.assertIn(part, text)
        self.assertNotIn("SECRET-MARKER", text)

    def test_active_is_not_the_selected_generation(self):
        self.active = "scope:12345678-1234-1234-1234-123456789013"
        code, text = self.run_audit()
        self.assertEqual(0, code)
        self.assertEqual(self.fixed, self.release)
        self.assertIn("未与引擎固定代对齐", text)
        self.assertEqual([args for args in self.calls if args[0] == "exec"],
                         [("exec", "dev-infra-recsys-redis-1", "redis-cli", "--json", "GET", "rec:scope:active")])

    def test_mismatches_do_not_short_circuit(self):
        self.image = "sha256:" + "3" * 64
        self.engine[audit.INSTANCE] = "__proto__"
        self.gateway[audit.SCOPE] = "other"
        code, text = self.run_audit(fail=True)
        self.assertEqual(1, code)
        self.assertEqual(text.count("缺口"), 5)
        self.assertNotIn("依据", text)
        self.assertNotIn("SECRET-MARKER", text)

    def test_local_bundle_is_not_a_release(self):
        with tempfile.TemporaryDirectory() as root:
            spec = {"environment": self.engine, "volumes": [{"source": root, "target": "/rank"}]}
            for revision, bundle, accepted in (("ci", "ci-probe", False), ("local", "local-verification", False),
                                               ("revision", "ci-probe", False), ("revision", "rank-v1", True)):
                raw = json.dumps(dict(codeRevision=revision, bundleId=bundle)).encode()
                Path(root, "manifest.json").write_bytes(raw)
                self.engine[audit.guard["RANK_SHA"]] = hashlib.sha256(raw).hexdigest()
                self.assertEqual(accepted, audit.check_origin(spec))
            self.engine[audit.guard["RANK_SHA"]] = "a" * 64
            self.assertFalse(audit.check_origin(spec))

    def test_unavailable_docker_does_not_leak_errors(self):
        out = io.StringIO()
        with patch.object(audit, "docker", side_effect=RuntimeError("SECRET-MARKER")), redirect_stdout(out):
            self.assertEqual(2, audit.main())
        self.assertNotIn("SECRET-MARKER", out.getvalue())
        self.assertEqual(3, out.getvalue().count("未核实"))


if __name__ == "__main__":
    unittest.main()
