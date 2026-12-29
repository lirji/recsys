#!/usr/bin/env python3
"""隔离检索试验。仅以确定性构造的中英文词族训练字符交叉注意力，输出独立校验的 ONNX。"""
import argparse
import hashlib
import inspect
import json
from pathlib import Path
import random
import re
import unicodedata

import numpy as np
import onnxruntime as ort
import torch
from torch import nn
from torch.nn import functional as F

TOKENIZER = "title-grams-v1/pair-codepoints-4093-head24-tail8-v1"
PROBE = ("月光灯塔", ["月光灯塔 (1997)", "雪原", "灯塔旁的月光", "Lighthouse"])
ALPHABETS = ("abcdefghijklmnopqrstuvwxyz", "月夜海岸灯塔星空原野春夏秋冬四季岛旅行风花雪山远方光河沙路桥边荫草")


def encode(text):
    word = [ord(c) % 4093 + 1 for c in unicodedata.normalize("NFKC", text).lower()
            if c.isalpha() or unicodedata.category(c).startswith("N")]
    if len(word) > 32:
        word = word[:24] + word[-8:]
    if not word:
        raise ValueError("规范化后的词为空")
    return word + [0] * (32 - len(word))


def rows(q, titles):
    return torch.tensor([encode(q) + encode(t) for t in titles], dtype=torch.long)


def samples():
    """同一字符序列及其不同年份只能整体分到训练或验证一侧。"""
    rng = random.Random(107)
    known = set()
    out = []
    while len(out) < 600:
        chars = ALPHABETS[len(out) % 2]
        length = rng.randint(4, 13)
        key = "".join(rng.choice(chars) for _ in range(length))
        if key in known:
            continue
        known.add(key)
        year = str(rng.randint(1900, 2025))
        wrong = "".join(rng.choice(chars) for _ in range(length))
        titles = [key, key + year, key + wrong[:2], wrong, wrong[:length // 2] + key[length // 2:],
                  key[::-1], wrong + year, key[:2] + wrong]
        out.append(rows(key, titles))
    return torch.stack(out).view(-1, 64), torch.tensor([1, 1, .8, 0, .15, .1, 0, .05] * 600)


class PairReranker(nn.Module):
    """在两个序列间同时计算正反交叉注意力，位置、匹配分布和覆盖率共同决定一对的相关性。"""
    def __init__(self):
        super().__init__()
        self.emb = nn.Embedding(4094, 24, padding_idx=0)
        self.register_buffer("delta", (torch.arange(32)[:, None] - torch.arange(32)[None, :]).abs().float())
        self.mlp = nn.Sequential(nn.Linear(6, 12), nn.Tanh(), nn.Linear(12, 1))

    def forward(self, pair):
        q, t = pair[:, :32], pair[:, 32:]
        qe, te = F.normalize(self.emb(q), dim=2), F.normalize(self.emb(t), dim=2)
        affinity = torch.matmul(qe, te.transpose(1, 2))
        qm, tm = (q != 0).float(), (t != 0).float()
        joint = affinity * 8 - self.delta * .3
        qt = torch.softmax(joint + (tm[:, None, :] - 1) * 1000, dim=2)
        tq = torch.softmax(joint + (qm[:, :, None] - 1) * 1000, dim=1)
        nq, nt = qm.sum(1).clamp(min=1), tm.sum(1).clamp(min=1)
        match = (q[:, :, None] == t[:, None, :]).float()
        features = torch.stack([
            ((qt * affinity).sum(2) * qm).sum(1) / nq,
            ((tq * affinity).sum(1) * tm).sum(1) / nt,
            ((qt * match).sum(2) * qm).sum(1) / nq,
            ((tq * match).sum(1) * tm).sum(1) / nt,
            ((qt * match / (1 + self.delta)).sum(2) * qm).sum(1) / nq,
            (nq - nt).abs() / (nq + nt)
        ], dim=1)
        return torch.sigmoid(self.mlp(features))


def export(directory, scope, dataset):
    if not re.fullmatch(r"[a-zA-Z0-9_-]{1,48}", scope) or not re.fullmatch("[0-9a-f]{64}", dataset):
        raise ValueError("范围或版本无效")
    torch.manual_seed(133)
    torch.set_num_threads(1)
    x, y = samples()
    split = 500 * 8
    model = PairReranker()
    optimizer = torch.optim.Adam(model.parameters(), lr=.02)
    for _ in range(6):
        for take in torch.randperm(split).split(128):
            optimizer.zero_grad()
            loss = F.binary_cross_entropy(model(x[take])[:, 0], y[take])
            loss.backward()
            optimizer.step()
    model.eval()
    with torch.no_grad():
        holdout = model(x[split:])[:, 0].reshape(-1, 8)
        good = (holdout[:, :2].min(1).values > holdout[:, 3:].max(1).values).float().mean().item()
    if good < .95:
        raise ValueError("合成留出词族未达到基本排序要求")
    directory.mkdir(parents=True, exist_ok=False)
    path = directory / "pair.onnx"
    options = {"dynamo": False} if "dynamo" in inspect.signature(torch.onnx.export).parameters else {}
    probe = rows(*PROBE)
    torch.onnx.export(model, probe, str(path), input_names=["pair"], output_names=["relevance"],
                      dynamic_axes={"pair": {0: "batch"}, "relevance": {0: "batch"}}, opset_version=17, **options)
    opts = ort.SessionOptions()
    opts.intra_op_num_threads = 1
    session = ort.InferenceSession(path.read_bytes(), opts, providers=["CPUExecutionProvider"])
    for batch in (x[:1], x[-64:], probe):
        actual = session.run(None, {"pair": batch.numpy()})[0]
        np.testing.assert_allclose(actual, model(batch).detach().numpy(), atol=2e-6, rtol=0)
    manifest = dict(schema=1, source="SANDBOX", scope=scope, dataset=dataset,
                    tokenizer=TOKENIZER, model=hashlib.sha256(path.read_bytes()).hexdigest(),
                    trainingFamilies=500, heldoutFamilies=100, correct=good, probe=actual[:, 0].tolist())
    data = json.dumps(manifest, sort_keys=True, separators=(",", ":"), allow_nan=False).encode()
    (directory / "pair.json").write_bytes(data)
    print("synthetic_heldout", good, "sha256", hashlib.sha256(data).hexdigest())


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--bundle", type=Path, required=True)
    parser.add_argument("--scope", required=True)
    parser.add_argument("--dataset", required=True)
    args = parser.parse_args()
    export(args.bundle, args.scope, args.dataset)
