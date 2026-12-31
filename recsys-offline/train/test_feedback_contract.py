"""训练入口共用准入函数的正反例。标准库可跑文件契约，pandas 可跑数据帧。"""
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
from importlib.util import find_spec

import feedback_contract as fc


class ContractTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name).resolve()
        self.manifest = self.root / fc.MANIFEST
        self.setup_kind(fc.INTERACTION)

    def setup_kind(self, kind):
        self.kind = kind
        self.csv = self.root / fc.FILES[kind]
        header = fc.columns(kind, fc.BASIC)
        self.row = ["1"]
        if kind == fc.INTERACTION:
            self.row.append("1")
        self.row.extend(["9223372036854775807", "2", "NA", "0", "1", "0", "0.5", "0"])
        if kind == fc.INTERACTION:
            self.row.extend(["9007199254740993", "cat", "1", "0"])
        counts = dict(rows=1, positive=1, negative=0, excluded=0, duplicates=0, shortfall=0)
        self.meta = dict(schema=2, scope="test", datasetId="a"*64, source="user_behavior", kind=kind,
                         policy="v2", policySha=fc.POLICY_SHA, playThreshold=None, cutoffMs=2000, splitAtMs=1000,
                         columns=header, denseOrder=fc.BASIC, sequenceOrder=fc.SEQ if kind == fc.INTERACTION else [],
                         seed=42, counts=dict(train=counts.copy(), valid=counts.copy()))
        self.publish()

    def publish(self, parts=("train", "valid")):
        data = [",".join(self.meta["columns"])] + [",".join([*self.row, part]) for part in parts]
        self.csv.write_text("\n".join(data) + "\n")
        self.meta["csvSha"] = fc.sha(self.csv.read_bytes())
        self.manifest.write_text(json.dumps(self.meta))
        self.pin = fc.sha(self.manifest.read_bytes())

    def load(self):
        return fc.load_samples(self.csv, self.pin, {self.kind}, ["split"])

    def test_frozen_ratings_are_only_admitted_as_proxies(self):
        for kind in (fc.RATING, fc.INTERACTION):
            self.setup_kind(kind)
            self.meta["source"] = "training_v1.published_rating"
            self.publish()
            self.assertEqual(self.load()[0]["kind"], kind)
            self.meta["observationsSha"] = "b" * 64
            self.publish()
            with self.assertRaises(ValueError):
                self.load()
            del self.meta["observationsSha"]
            self.meta["source"] = "other.published_rating"
            self.publish()
            with self.assertRaises(ValueError):
                self.load()

    def test_identity_and_snapshot(self):
        _, data = self.load()
        self.csv.write_bytes(b"replaced")
        self.assertIn(b"9223372036854775807", data)
        with self.assertRaises(ValueError):
            self.load()
        self.publish()
        self.csv.rename(self.root / "other")
        self.csv.symlink_to(self.root / "other")
        with self.assertRaises(ValueError):
            self.load()

    def test_pins_and_semantics(self):
        for pin, kind in [(None, self.kind), ("0"*64, self.kind), (self.pin, fc.VISIBLE), (self.pin, fc.RATING)]:
            with self.assertRaises(ValueError):
                fc.load_samples(self.csv, pin, {kind}, [])
        self.manifest.write_text('{"schema":2,' + self.manifest.read_text()[1:])
        self.pin = fc.sha(self.manifest.read_bytes())
        with self.assertRaises(ValueError):
            self.load()

    def test_structural_and_numeric_errors_even_when_rehashed(self):
        for key, value in [("item_id", "2.0"), ("user_id", str(2**63)), ("seq_len", "2"),
                           ("seq_items", "1e3"), ("seq_cats", ""), ("label_click", "0"),
                           ("label_like", "2"), ("item_avg_rating", "NaN"), ("item_pop_norm", "1e99")]:
            with self.subTest(column=key):
                self.setup_kind(fc.INTERACTION)
                self.row[self.meta["columns"].index(key)] = value
                self.publish()
                with self.assertRaises(ValueError):
                    self.load()

    def test_bad_order_counts_and_duplicate_columns(self):
        self.publish(("valid", "train"))
        with self.assertRaises(ValueError):
            self.load()
        self.meta["counts"]["valid"]["rows"] = 2
        self.publish()
        with self.assertRaises(ValueError):
            self.load()
        self.setup_kind(fc.RATING)
        self.meta["columns"][2] = "user_id"
        self.publish()
        with self.assertRaises(ValueError):
            self.load()

    @unittest.skipUnless(find_spec("pandas"), "本项需要 pandas")
    def test_frame_preserves_ids_vocab_and_time_split(self):
        for kind in (fc.INTERACTION, fc.RATING):
            self.setup_kind(kind)
            with patch.dict(os.environ, RECSYS_SAMPLE_DIR=str(self.root), RECSYS_SAMPLE_MANIFEST_SHA256=self.pin):
                df = fc.read_frame(self.csv, kind, False)
                self.assertEqual(list(fc.training_rows(df).split), ["train"])
                self.assertEqual(int(df.user_id.iloc[0]), 2**63 - 1)
                self.assertEqual(df.category.iloc[0], "NA")
                if kind == fc.INTERACTION:
                    self.assertEqual(df.seq_items.iloc[0], "9007199254740993")
                with self.assertRaises(ValueError):
                    fc.read_frame(self.csv, kind, True)
                self.csv.write_bytes(b"changed")
                with self.assertRaises(ValueError):
                    fc.read_frame(self.csv, kind)
                self.assertFalse(list(self.root.glob("*.feedback.json")))

    @unittest.skipUnless(find_spec("pandas"), "本项需要 pandas")
    def test_each_trainer_reaches_only_its_own_validated_input(self):
        # 逐个运行入口，到真实数据帧读取结束为止。此处不加载模型或写入制品。
        import importlib
        import pandas  # 在临时模块表外初始化原生扩展
        import sys
        from types import ModuleType
        torch = ModuleType("torch")
        torch.nn = ModuleType("torch.nn")
        torch.nn.Module = object
        torch.nn.functional = ModuleType("torch.nn.functional")
        modules = {"torch": torch, "torch.nn": torch.nn, "torch.nn.functional": torch.nn.functional}
        original = fc.read_frame

        class Accepted(Exception):
            pass

        def checked(*args, **kwargs):
            frame = original(*args, **kwargs)
            self.assertEqual(frame.attrs["feedback"]["kind"], self.kind)
            raise Accepted

        for model in "lgbm deepfm dcn two_tower mmoe ple din dien sim mind lightgcn tiger".split():
            with self.subTest(model=model), patch.dict(sys.modules, modules), patch.object(sys, "argv", [model]):
                self.setup_kind(fc.RATING if model in ("lgbm", "deepfm", "dcn", "two_tower") else fc.INTERACTION)
                with patch.dict(os.environ, RECSYS_SAMPLE_DIR=str(self.root), RECSYS_SAMPLE_MANIFEST_SHA256=self.pin):
                    trainer = importlib.import_module("train_" + model)
                    if model == "sim":
                        trainer = trainer.T
                    if model == "tiger":
                        trainer.SEMID = str(self.csv)
                    with patch.object(fc, "read_frame", checked):
                        with self.assertRaises(Accepted):
                            trainer.main()
                        self.csv.write_bytes(b"replaced")
                        with self.assertRaises(ValueError):
                            trainer.main()
