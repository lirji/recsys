"""隔离合成数据。任何失败均不得产生或覆盖制品。"""
import json
import tempfile
import unittest
from pathlib import Path
from unittest import mock
import sys

import numpy as np
import onnx  # 先注册原生类型，避免模拟缺依赖时二次加载同一扩展。
import torch
import train_dfm as t


class DfmTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.output = self.root / "bundle"
        self.args = ["--samples-dir", str(self.root), "--output", str(self.output), "--min-per-class", "1",
                     "--max-valid-nll", "10", "--code-revision", "1" * 40, "--epochs", "1"]
        self.rows = [[str(i % 2), "0.5" if i % 2 else "-1", "1", str(2**63 - 1), "1",
                      "valid-only" if i >= 2 else "a", *(["0.1"] * 5), "valid" if i >= 2 else "train"]
                     for i in range(4)]
        self.write()

    def write(self, mode="SYNTHETIC"):
        header = ["converted", "delay_days", "elapsed_days"] + t.SPARSE_ORDER + t.DENSE_COLS + ["split"]
        data = "".join(",".join(r) + "\n" for r in [header] + self.rows).encode()
        lineage = b"".join(t.canonical([i, i+10 if i % 2 else "", "v", r[-1]]) + b"\n"
                           for i, r in enumerate(self.rows))
        window = dict(start="2026-01-01T00:00:00Z", split="2026-01-02T00:00:00Z", cutoff="2026-01-03T00:00:00Z",
                      watermark="2026-01-03T00:00:00Z", gaps=[], zone="Z", horizonSeconds=86400,
                      source="ad_event", sourceId="test", snapshotId="fixture")
        quality = {p + k: n for p in ("train", "valid") for k, n in (("Rows", 2), ("Positive", 1), ("Negative", 1))}
        meta = dict(schemaVersion=1, mode=mode, window=window, quality=quality, sourceRows=8,
                    featureOrder=t.DENSE_COLS, snapshotSha256="2" * 64, samplesSha256=t.digest(data),
                    lineageSha256=t.digest(lineage), approvalRef="fixture")
        for name, raw in (("samples.csv", data), ("lineage.jsonl", lineage), ("manifest.json", t.canonical(meta))):
            (self.root / name).write_bytes(raw)

    def reject(self, args=None):
        with self.assertRaises((ValueError, FloatingPointError, ImportError)):
            t.main(args or self.args)
        self.assertFalse(self.output.exists())

    def test_split_vocab_signature_and_immutable_version(self):
        t.main(self.args)
        self.assertEqual({"a": 1}, json.loads((self.output / t.VOCAB).read_bytes()))
        before = (self.output / "manifest.json").read_bytes()
        self.assertEqual("SYNTHETIC", json.loads(before)["mode"])
        with self.assertRaises(ValueError):
            t.main(self.args)
        self.assertEqual(before, (self.output / "manifest.json").read_bytes())

    def test_invalid_values(self):
        for i, index, value in ((0, 0, "2"), (1, 1, "-1"), (0, 1, "0"), (1, 1, "1.1"), (0, 2, "-1"),
                                (0, 3, str(2**63)), (0, 4, "1.0"), (0, 5, ""), (0, 6, "NaN"),
                                (0, 6, "1e41"), (0, 6, "inf"), (0, -1, "invalid")):
            with self.subTest(value=value):
                old = self.rows[i][index]
                self.rows[i][index] = value
                self.write()
                self.reject()
                self.rows[i][index] = old

    def test_tamper_and_approval(self):
        (self.root / "samples.csv").write_bytes(b"")
        self.reject()
        self.write("APPROVED")
        self.reject()

    def test_empty_valid_or_missing_class(self):
        self.rows.pop()
        self.write()
        self.reject()
        self.rows.pop()
        self.write()
        self.reject()

    def test_missing_best_threshold_and_runtime(self):
        self.reject(self.args + ["--epochs", "0"])
        self.reject(self.args + ["--min-per-class", "2"])
        self.reject(self.args + ["--max-valid-nll", "-100"])
        with mock.patch.dict(sys.modules, {"onnxruntime": None}):
            self.reject()
        with mock.patch.object(t, "dfm_nll", return_value=torch.tensor(np.nan)):
            self.reject()


if __name__ == "__main__":
    unittest.main()
