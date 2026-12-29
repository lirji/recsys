#!/usr/bin/env python3
"""延迟反馈 CVR · Chapelle 2014 DFM 训练 → ONNX 导出(PyTorch,A6)。

**解决什么**:广告 pCVR 现复用推荐 MMoE 的 cvr 头,但转化有延迟——训练时"已点击未转化"被当硬负例,
即使日后会转化 → 系统性低估 pCVR(删失偏置)。本训练器做 Chapelle 2014 带删失**联合**估计:
  - CVR 头  p(x) = sigmoid(w_c·body(x))         —— 该点击**终将转化**的概率(= 去偏 pCVR,导出此头)
  - 延迟头 λ(x) = softplus(w_d·body(x)) + ε      —— 指数延迟率(仅训练,不导出;类比 PAL 位置塔)

删失似然(每条**点击**样本,观测于点击后 elapsed=e;转化则观测延迟 d):
  - converted=1: p·λ·e^(−λd)              → NLL = −log p − log λ + λd
  - converted=0: (1−p) + p·e^(−λe)        → NLL = −log((1−p) + p·e^(−λe))
关键去偏:e 小(刚点击)时 e^(−λe)→1 ⇒ 负例几乎不罚(还判断不了);e 大才逐渐当真负例。

仅接受 gen-ad-cvr-samples 生成的冻结目录。使用 train_dfm.py --help 查看门槛与版本参数。
"""
import argparse
import hashlib
import io
import json
import os
import re
import tempfile
from datetime import datetime, timezone
from importlib.metadata import version
from pathlib import Path

import numpy as np
import pandas as pd
import torch
import torch.nn as nn
import torch.nn.functional as F

# 稀疏编码契约(与 Java SparseFeatureEncoder / train_deepfm.py 逐位一致)
USER_BUCKETS = 5000
ITEM_BUCKETS = 20000
EMBED_DIM = 16

# 稠密特征列顺序(= Java FeatureAssembler.FEATURE_ORDER)
DENSE_COLS = [
    "item_pop_norm",
    "item_avg_rating",
    "user_act_norm",
    "user_avg_rating",
    "user_cat_affinity",
]
SPARSE_ORDER = ["user_id", "item_id", "category"]


def build_vocab(categories):
    cats = sorted({c for c in categories if isinstance(c, str) and c != ""})
    return {c: i + 1 for i, c in enumerate(cats)}


def encode_sparse(df, vocab):
    user = (df["user_id"].astype("int64") % USER_BUCKETS).to_numpy()
    item = (df["item_id"].astype("int64") % ITEM_BUCKETS).to_numpy()
    cat = df["category"].map(lambda c: vocab.get(c, 0) if isinstance(c, str) else 0).to_numpy()
    return np.stack([user, item, cat], axis=1).astype("int64")


def dfm_nll(cvr_logit, delay_log, converted, delay, elapsed):
    """Chapelle 删失负对数似然(逐样本按 converted 分支,均值聚合)。"""
    cl = cvr_logit.squeeze(1)
    logp = F.logsigmoid(cl)          # log p
    log1mp = F.logsigmoid(-cl)       # log(1 - p)
    p = torch.sigmoid(cl)
    lam = F.softplus(delay_log.squeeze(1)) + 1e-4    # 延迟率 > 0
    # converted=1: −log p − log λ + λ·delay
    loss_conv = -(logp + torch.log(lam) - lam * delay)
    # converted=0: −log((1−p) + p·e^(−λ·elapsed))
    term = torch.exp(log1mp) + p * torch.exp(-lam * elapsed)
    loss_cens = -torch.log(term.clamp_min(1e-12))
    return (converted * loss_conv + (1.0 - converted) * loss_cens).mean()


class Dfm(nn.Module):
    """共享 embedding + DNN body,两线性头:cvr_logit、delay_log_rate。"""

    def __init__(self, cardinalities, n_dense, embed_dim):
        super().__init__()
        self.n_fields = len(cardinalities)
        self.emb = nn.ModuleList([nn.Embedding(c, embed_dim) for c in cardinalities])
        input_dim = self.n_fields * embed_dim + n_dense
        self.body = nn.Sequential(
            nn.Linear(input_dim, 128), nn.ReLU(), nn.Dropout(0.2),
            nn.Linear(128, 64), nn.ReLU(),
        )
        self.cvr_head = nn.Linear(64, 1)
        self.delay_head = nn.Linear(64, 1)
        for e in self.emb:
            nn.init.normal_(e.weight, std=0.01)

    def forward(self, dense, sparse):
        embeds = [self.emb[j](sparse[:, j]) for j in range(self.n_fields)]
        x = torch.cat(embeds + [dense], dim=1)
        h = self.body(x)
        return self.cvr_head(h), self.delay_head(h)


class CvrHead(nn.Module):
    """导出包装:只出去偏 pCVR = sigmoid(cvr_logit)(延迟头不入图)。"""

    def __init__(self, dfm):
        super().__init__()
        self.dfm = dfm

    def forward(self, dense, sparse):
        cvr_logit, _ = self.dfm(dense, sparse)
        return torch.sigmoid(cvr_logit)


MODEL = "model_dfm_cvr.onnx"
SCHEMA = "dfm_cvr_schema.json"
VOCAB = "dfm_cvr_category_vocab.json"
TOLERANCE = 1e-5


def digest(data):
    return hashlib.sha256(data).hexdigest()


def canonical(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True, allow_nan=False).encode("utf-8")


def require(condition, message):
    if not condition:
        raise ValueError(message)


def dataset(args):
    """使用同一份字节校验与解析，避免校验后又读到另一个版本。"""
    directory = args.samples_dir
    metadata = (directory / "manifest.json").read_bytes()
    m = json.loads(metadata)
    require(m["schemaVersion"] == 1 and m["featureOrder"] == DENSE_COLS, "错误的样本版本或特征顺序")
    w = m["window"]
    times = [datetime.fromisoformat(w[k].replace("Z", "+00:00")) for k in ("start", "split", "cutoff", "watermark")]
    require(all(t.tzinfo == timezone.utc for t in times) and times[0] < times[1] < times[2]
            and times[1] < times[3] and w["gaps"] == [] and w["zone"] and w["sourceId"] and w["snapshotId"]
            and w["source"] in ("ad_event", "ad_event_log") and re.fullmatch("[a-f0-9]{64}", m["snapshotSha256"])
            and type(w["horizonSeconds"]) is int and w["horizonSeconds"] > 0, "窗口或来源不可用")
    require(args.min_per_class > 0 and np.isfinite(args.max_valid_nll) and args.epochs > 0
            and re.fullmatch("[a-f0-9]{40,64}", args.code_revision), "必须提供有效训练门槛及代码提交")
    policy = {"samplesManifestSha256": digest(metadata), "codeRevision": args.code_revision,
              "codeSha256": digest(Path(__file__).read_bytes()), "minPerClass": args.min_per_class,
              "maxValidNll": args.max_valid_nll, "epochs": args.epochs, "seed": 42}
    # 训练审批独立绑定数据、执行代码、阈值和训练参数。合成包始终只能用于隔离校验。
    if m["mode"] != "SYNTHETIC":
        require(m["mode"] == "APPROVED" and m["approvalRef"].strip() and
                digest(canonical(policy)) == os.getenv("RECSYS_CVR_APPROVED_TRAINING_SHA256"), "缺少训练审批")
    csv = (directory / "samples.csv").read_bytes()
    lineage = (directory / "lineage.jsonl").read_bytes()
    require(digest(csv) == m["samplesSha256"] and digest(lineage) == m["lineageSha256"], "样本摘要不符")
    df = pd.read_csv(io.BytesIO(csv), dtype=str, keep_default_na=False, engine="python")
    require(list(df) == ["converted", "delay_days", "elapsed_days"] + SPARSE_ORDER + DENSE_COLS + ["split"]
            and df.index.equals(pd.RangeIndex(len(df))) and not df.isna().any().any(), "错误的样本格式")
    require(df.converted.isin(["0", "1"]).all() and df.split.isin(["train", "valid"]).all()
            and df.category.str.strip().ne("").all(), "非法标签、分区或类目")
    for name in ("user_id", "item_id"):
        require(df[name].str.fullmatch("[1-9][0-9]{0,18}").all()
                and all(int(x) < 2**63 for x in df[name]), "稀疏 ID 非法")
    links = [json.loads(line) for line in lineage.splitlines()]
    require(len(links) == len(df) <= m["sourceRows"] <= 100000 and len({x[0] for x in links}) == len(df)
            and all(link[3] == part and link[2] and (link[1] != "") == (label == "1")
                    for link, part, label in zip(links, df.split, df.converted)), "样本关联不符")
    for part in ("train", "valid"):
        labels = df.converted[df.split == part]
        positives = int((labels == "1").sum())
        negatives = len(labels) - positives
        q = m["quality"]
        require(min(positives, negatives) >= args.min_per_class and len(labels) == q[part + "Rows"]
                and positives == q[part + "Positive"] and negatives == q[part + "Negative"], "类目数量或质量门槛未通过")
    train = (df.split == "train").to_numpy()
    vocab = build_vocab(df.category[train])
    sparse = encode_sparse(df, vocab)
    dense = df[DENSE_COLS].to_numpy(dtype=np.float64)
    delay = df.delay_days.to_numpy(dtype=np.float64)
    elapsed = df.elapsed_days.to_numpy(dtype=np.float64)
    converted = df.converted.to_numpy(dtype=np.float32)
    require(np.all(elapsed == w["horizonSeconds"] / 86400.0) and np.all(np.where(
        converted == 1, (delay >= 0) & (delay < elapsed), delay == -1)), "非法延迟、哨兵或未成熟样本")
    # 未转化只参加删失似然。已转化时间不允许被裁剪、下溢或舍入到窗口外。
    delay = np.where(converted == 1, delay, 0)
    with np.errstate(over="raise", invalid="raise"):
        for data in (dense, delay, elapsed):
            reduced = data.astype(np.float32)
            require(np.isfinite(reduced).all() and not np.any((reduced == 0) & (data != 0)), "非有限或下溢特征")
        require(np.all(delay.astype(np.float32) < elapsed.astype(np.float32)), "时间精度不足")
    tensors = [torch.tensor(data, dtype=torch.float32) for data in (dense, converted, delay, elapsed)]
    return m, policy, vocab, train, (tensors[0], torch.from_numpy(sparse), *tensors[1:])


def fit(data, train, policy, cardinalities):
    torch.manual_seed(policy["seed"])
    torch.set_num_threads(1)
    model = Dfm(cardinalities, n_dense=len(DENSE_COLS), embed_dim=EMBED_DIM)
    tr, va = (torch.from_numpy(np.flatnonzero(mask)) for mask in (train, ~train))
    opt = torch.optim.Adam(model.parameters(), lr=1e-3, weight_decay=1e-5)
    best_loss, best_state, best_epoch = float("inf"), None, 0

    def loss_at(idx):
        dense, sparse, converted, delay, elapsed = (x[idx] for x in data)
        cvr, rate = model(dense, sparse)
        loss = dfm_nll(cvr, rate, converted, delay, elapsed)
        require(all(torch.isfinite(x).all() for x in (cvr, rate, loss)), "非有限预测或损失")
        return loss

    for epoch in range(1, policy["epochs"] + 1):
        model.train()
        for idx in tr[torch.randperm(len(tr))].split(1024):
            opt.zero_grad()
            loss_at(idx).backward()
            require(all(p.grad is not None and torch.isfinite(p.grad).all() for p in model.parameters()), "梯度异常")
            opt.step()
        model.eval()
        with torch.no_grad():
            valid = sum(loss_at(ix).item() * len(ix) for ix in va.split(1024)) / len(va)
        if valid < best_loss - 1e-5:
            best_loss, best_epoch = valid, epoch
            best_state = {k: v.clone() for k, v in model.state_dict().items()}
        elif epoch - best_epoch >= 4:
            break
    require(best_state is not None and best_loss <= policy["maxValidNll"], "无可发布的最佳模型")
    model.load_state_dict(best_state)
    return model.eval(), {"bestEpoch": best_epoch, "validNll": best_loss}


def export_onnx(stage, model, vocab, cardinalities, data):
    import onnx
    import onnxruntime as ort

    head = CvrHead(model).eval()
    # 固定样本和 Java 空特征默认值一致，验证 OOV、非零 ID 和跨运行时误差。
    dense = torch.tensor([[0., .7, 0., .7, .7]])
    sparse = torch.tensor([[42, 1, 0]], dtype=torch.int64)
    path = stage / MODEL
    torch.onnx.export(head, (dense, sparse), str(path), input_names=["dense", "sparse"], output_names=["pcvr"],
                      dynamic_axes={name: {0: "N"} for name in ("dense", "sparse", "pcvr")},
                      opset_version=17, **({"dynamo": False} if int(torch.__version__.split(".")[1]) >= 5 else {}))
    graph = onnx.load(path, load_external_data=False)
    require(all(not onnx.external_data_helper.uses_external_data(x) for x in graph.graph.initializer), "禁止外部权重")
    graph.ir_version = 9
    onnx.checker.check_model(graph)
    onnx.save_model(graph, path, save_as_external_data=False)
    options = ort.SessionOptions()
    options.intra_op_num_threads = 1
    session = ort.InferenceSession(path.read_bytes(), options, providers=["CPUExecutionProvider"])
    signature = [(i.name, i.type, i.shape) for i in session.get_inputs() + session.get_outputs()]
    require(signature == [("dense", "tensor(float)", ["N", 5]), ("sparse", "tensor(int64)", ["N", 3]),
                          ("pcvr", "tensor(float)", ["N", 1])], "ONNX 契约不符")
    with torch.no_grad():
        for d, s in [(dense, sparse), (dense.repeat(3, 1), sparse.repeat(3, 1)), (data[0][:1024], data[1][:1024])]:
            pred = session.run(["pcvr"], {"dense": d.numpy(), "sparse": s.numpy()})[0]
            require(pred.shape == (len(d), 1) and np.all((pred >= 0) & (pred <= 1))
                    and np.allclose(pred, head(d, s).numpy(), rtol=0, atol=TOLERANCE), "推理概率或精度错误")
    schema = {"model": "dfm_cvr", "dense_order": DENSE_COLS, "sparse_order": SPARSE_ORDER,
              "user_buckets": USER_BUCKETS, "item_buckets": ITEM_BUCKETS, "embed_dim": EMBED_DIM,
              "sparse_cardinalities": cardinalities, "semantic_id": False}
    (stage / SCHEMA).write_bytes(canonical(schema))
    (stage / VOCAB).write_bytes(canonical(vocab))
    return head(dense, sparse).item()


def main(argv=None):
    parser = argparse.ArgumentParser(description="训练冻结 CVR 样本并校验独立候选包")
    parser.add_argument("--samples-dir", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--min-per-class", type=int, required=True)
    parser.add_argument("--max-valid-nll", type=float, required=True)
    parser.add_argument("--code-revision", required=True)
    parser.add_argument("--epochs", type=int, default=40)
    args = parser.parse_args(argv)
    require(not args.output.exists() and not args.output.is_symlink(), "禁止覆盖制品版本")
    m, policy, vocab, train, data = dataset(args)
    cardinalities = [USER_BUCKETS, ITEM_BUCKETS, len(vocab) + 1]
    model, metrics = fit(data, train, policy, cardinalities)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=args.output.parent) as folder:
        stage = Path(folder)
        probe = export_onnx(stage, model, vocab, cardinalities, data)
        manifest = {"schemaVersion": 1, "mode": m["mode"], "dataset": m, "training": policy, "metrics": metrics,
                    "probe": probe, "tolerance": TOLERANCE,
                    "dependencies": {n: version(n) for n in ("torch", "numpy", "pandas", "onnx", "onnxruntime")},
                    "files": {name: digest((stage / name).read_bytes()) for name in (MODEL, SCHEMA, VOCAB)}}
        content = canonical(manifest)
        (stage / "manifest.json").write_bytes(content)
        stage.rename(args.output)
    print(f'{m["mode"]} 已通过 Python 校验，待 Java 隔离验收，清单 SHA-256 {digest(content)}')


if __name__ == "__main__":
    main()
