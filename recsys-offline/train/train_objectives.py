#!/usr/bin/env python3
"""独立五头 MMoE，使用决策时稠密特征和条件掩码。导出含校准的动态批 ONNX 与留出报告。"""
import argparse
import hashlib
import inspect
import json
from pathlib import Path
import re

import numpy as np
import onnxruntime as ort
from sklearn.metrics import roc_auc_score
import torch
from torch import nn

ORDER = ["item_pop_norm", "item_avg_rating", "user_act_norm", "user_avg_rating", "user_cat_affinity"]
HEADS = ["click", "play", "watched", "completed", "favorite"]
WEIGHTS = [0.45, 0.25, 0.15, 0.15]
SPLITS = ("train", "calibrate", "test")


def require(ok):
    if not ok:
        raise ValueError("样本或输出未满足五目标版本契约")


def sha(raw):
    return hashlib.sha256(raw).hexdigest()


def unique(pairs):
    out = {}
    for key, value in pairs:
        require(key not in out)
        out[key] = value
    return out


def read(path, pin):
    require(path.is_file() and not path.is_symlink() and path.stat().st_size <= 64 * 1024 * 1024)
    raw = path.read_bytes()
    require(sha(raw) == pin)
    data = json.loads(raw, object_pairs_hook=unique)
    require(type(data['schema']) is int and data['schema'] in (1, 2) and data['source'] in ('SANDBOX', 'VERIFIED_VISIBLE') and data['order'] == ORDER)
    for k in ('observations', 'targets', 'dataset'):
        require(re.fullmatch('[a-f0-9]{64}', data[k]))
    for k in ('scope', 'features'):
        require(re.fullmatch('[a-zA-Z0-9_][a-zA-Z0-9_.:-]{0,127}', data[k]))
    require(0 <= data['retained'] <= data['retentionUsers'] <= data['uniqueUsers'])
    splits = SPLITS if data['schema'] == 1 else FOUR
    if data['schema'] == 2:
        windows = data['windows']
        edges, counts = windows['boundaries'], windows['skipped']
        require(len(edges) == 5 and all(type(v) is int for v in edges)
                and all(a < b for a, b in zip(edges, edges[1:]))
                and type(windows['horizon']) is int and windows['horizon'] > 0
                and len(counts) == 3 and all(type(n) is int and n >= 0 for n in counts)
                and sum(counts) == data['embargoed'])
    else:
        require('windows' not in data)
    arrays = {}
    for row in data['rows']:
        require(row['split'] in splits and len(row['dense']) == len(ORDER)
                and row['length'] in ('UNKNOWN', 'SHORT', 'MID', 'LONG'))
        require(all(type(v) in (float, int) and 0 <= v <= 1 for v in row['dense']))
        for key in ('click', 'play', 'completed', 'favorite'):
            require((key != 'click' and row[key] is None) or (type(row[key]) is int and row[key] in (0, 1)))
        require(row['click'] or (row['play'] is None and row['favorite'] is None))
        if row['watched'] is None:
            # Java 对已播且时长已知的行必定同时输出观看比例与完播，不能双缺失后静默缩小分母。
            require(row['completed'] is None and (row['play'] != 1 or row['length'] == 'UNKNOWN'))
        else:
            require(row['play'] == 1 and row['length'] != 'UNKNOWN' and type(row['watched']) in (int, float)
                    and 0 < row['watched'] <= 1 and row['completed'] == int(row['watched'] == 1))
    for name in splits:
        rows = [r for r in data['rows'] if r['split'] == name]
        require(rows)
        x = torch.tensor([r['dense'] for r in rows], dtype=torch.float32)
        y = torch.tensor([[np.nan if r[h] is None else r[h] for h in HEADS] for r in rows], dtype=torch.float32)
        for column in y.T:
            valid = column[~torch.isnan(column)]
            if data['schema'] == 2 and name != 'train':
                continue
            require(len(valid) >= 10 and torch.min(valid) != torch.max(valid))
        arrays[name] = (x, y, np.array([r['length'] for r in rows]))
    return data, arrays


class ObjectiveModel(nn.Module):
    """每个目标有独立门控，共享三个轻量专家。校准参数随模型一同冻结。"""

    def __init__(self):
        super().__init__()
        self.experts = nn.ModuleList(nn.Sequential(nn.Linear(5, 24), nn.ReLU(), nn.Linear(24, 12),
                                                   nn.ReLU()) for _ in range(3))
        self.gates = nn.ModuleList(nn.Linear(5, 3) for _ in HEADS)
        self.towers = nn.ModuleList(nn.Linear(12, 1) for _ in HEADS)
        self.register_buffer("slope", torch.ones(len(HEADS)))
        self.register_buffer("offset", torch.zeros(len(HEADS)))

    def logits(self, features):
        experts = torch.stack([expert(features) for expert in self.experts], dim=1)
        return torch.cat([head((experts * torch.softmax(gate(features), dim=1).unsqueeze(2)).sum(1))
                          for gate, head in zip(self.gates, self.towers)], dim=1)

    def forward(self, features):
        return torch.sigmoid(self.logits(features) * self.slope + self.offset)


def loss(logits, targets):
    # 先按列选取有效值，缺测值从不参与损失或梯度，也不把大分母的点击头赋予额外权重。
    parts = []
    for pred, y in zip(logits.T, targets.T):
        take = ~torch.isnan(y)
        parts.append(nn.functional.binary_cross_entropy_with_logits(pred[take], y[take]))
    return torch.stack(parts).mean()


def fit(arrays):
    # 兼容 v1 调用方。训练和拟合函数只接收允许使用的两段。
    return fit_partitions(arrays['train'], arrays['calibrate'])


def network(train):
    torch.set_num_threads(1)
    torch.manual_seed(327)
    model = ObjectiveModel()
    x, y, _ = train
    optimizer = torch.optim.AdamW(model.parameters(), lr=.014, weight_decay=.02)
    for _ in range(72):
        optimizer.zero_grad()
        objective = loss(model.logits(x), y)
        objective.backward()
        optimizer.step()
    model.eval()
    return model


def fit_partitions(train, calibrate):
    model = network(train)
    x, y, _ = calibrate
    raw = model.logits(x).detach()
    slope = nn.Parameter(torch.ones(len(HEADS)))
    offset = nn.Parameter(torch.zeros(len(HEADS)))
    calibration = torch.optim.Adam([slope, offset], lr=.025)
    for _ in range(100):
        calibration.zero_grad()
        objective = loss(raw*slope+offset, y) + .005*((slope-1)**2 + offset**2).mean()
        objective.backward()
        calibration.step()
        with torch.no_grad():
            slope.clamp_(.25, 4)
            offset.clamp_(-4, 4)
    model.slope.copy_(slope.detach())
    model.offset.copy_(offset.detach())
    return model


def metrics(pred, truth):
    valid = ~np.isnan(truth)
    scores, labels = pred[valid].astype(float), truth[valid].astype(float)
    n = len(scores)
    if not n:
        return dict(n=0, coverage=0, brier=None, ece=None, auc=None)
    bins = np.minimum((scores * 10).astype(int), 9)
    ece = sum(abs((scores[bins == k] - labels[bins == k]).sum()) for k in range(10)) / n
    auc = float(roc_auc_score(labels, scores)) if set(labels) == {0, 1} else None
    return dict(n=n, coverage=n/len(truth), brier=float(np.mean((scores-labels)**2)), ece=float(ece), auc=auc)


POLICY = sha(b"conditional-logit-v2|adam100:.025:.005|a:.25:4|b:-4:4|30:5|ece10:brier:1e-8|auc:1e-6|watched:identity")
FOUR = ('train', 'calibration_fit', 'calibration_select', 'test')


def measure(pred, truth, head):
    """单独报告连续误差与二元分箱，覆盖率始终以本层行数为分母。"""
    take = ~np.isnan(truth)
    p, y = pred[take].astype(float), truth[take].astype(float)
    require(np.isfinite(p).all() and (p >= 0).all() and (p <= 1).all())
    if head == 'watched':
        return dict(n=len(y), coverage=len(y)/len(truth) if len(y) else 0,
                    mse=float(np.mean((p-y)**2)) if len(y) else None,
                    mae=float(np.mean(abs(p-y))) if len(y) else None)
    result = metrics(pred, truth)
    bins = np.minimum((p*10).astype(int), 9)
    result.update(positive=int(y.sum()), bins=[])
    for k in range(10):
        inside = bins == k
        result['bins'].append([int(inside.sum()), float(p[inside].mean()) if inside.any() else None,
                               float(y[inside].mean()) if inside.any() else None])
    return result


def sufficient(y):
    return np.isfinite(y).sum() >= 30 and min((y == k).sum() for k in (0, 1)) >= 5


def transform(z, y, affine):
    a = nn.Parameter(torch.tensor(1.))
    b = nn.Parameter(torch.tensor(0.), requires_grad=affine)
    optimizer = torch.optim.Adam([a, b] if affine else [a], lr=.025)
    take = ~torch.isnan(y)
    for _ in range(100):
        optimizer.zero_grad()
        objective = nn.functional.binary_cross_entropy_with_logits(z[take]*a+b, y[take])
        (objective + .005*((a-1)**2+b**2)).backward()
        optimizer.step()
        with torch.no_grad():
            a.clamp_(.25, 4)
            b.clamp_(-4, 4)
    require(torch.isfinite(a) and torch.isfinite(b))
    return a.item(), b.item()


def winner(options):
    # 固定方法顺序，数值平局时保留参数更少者。
    best = 'IDENTITY'
    raw = options[best]
    for method in ('TEMPERATURE', 'AFFINE'):
        if method not in options:
            continue
        cur = options[method]
        if any(cur[k] > raw[k] for k in ('brier', 'ece')):
            continue
        for key in ('brier', 'ece'):
            delta = cur[key] - options[best][key]
            if abs(delta) > 1e-8:
                if delta < 0:
                    best = method
                break
    return best


def choose(fit_z, fit_y, select_z, select_y):
    selection = {}
    for i, head in enumerate(HEADS):
        y, truth = fit_y[:, i], select_y[:, i].numpy()
        options = {'IDENTITY': (1., 0.)}
        reason = 'CONTINUOUS' if head == 'watched' else 'INSUFFICIENT'
        if head != 'watched' and sufficient(y.numpy()) and sufficient(truth):
            reason = 'COMPARED'
            for method in ('TEMPERATURE', 'AFFINE'):
                options[method] = transform(fit_z[:, i], y, method == 'AFFINE')
        comparisons = {name: dict(a=a, b=b, **measure(torch.sigmoid(select_z[:, i]*a+b).numpy(), truth, head))
                       for name, (a, b) in options.items()}
        method = winner(comparisons)
        a, b = options[method]
        selection[head] = dict(method=method, a=a, b=b, reason=reason, nFit=int(torch.isfinite(y).sum()),
                               nSelect=int(np.isfinite(truth).sum()), comparisons=comparisons)
    return selection


def selection_pin(selection):
    # float32 原始位模式跨语言一致，不依赖 JSON 浮点格式。
    import struct
    rows = []
    for head in HEADS:
        s = selection[head]
        rows.append('|'.join([head, s['method'], s['reason'], str(s['nFit']), str(s['nSelect']),
                              struct.pack('>ff', s['a'], s['b']).hex()]))
    return sha('\n'.join(rows).encode())


def freeze(train, fitting, selecting):
    model = network(train)
    with torch.no_grad():
        fit_z, select_z = model.logits(fitting[0]), model.logits(selecting[0])
    selection = choose(fit_z, fitting[1], select_z, selecting[1])
    for i, head in enumerate(HEADS):
        model.slope[i], model.offset[i] = selection[head]['a'], selection[head]['b']
    return model, selection, selection_pin(selection)


def calibration_audit(raw, candidate, truth):
    """同一有效掩码比较五头，不用缺测值填零。仅诊断，不能授予发布资格。"""
    require(raw.shape == candidate.shape == truth.shape and truth.ndim == 2 and truth.shape[1] == len(HEADS))
    for scores in (raw, candidate):
        require(np.isfinite(scores).all() and (scores >= 0).all() and (scores <= 1).all())
    failures, sparse = [], []
    for i, head in enumerate(HEADS):
        y = truth[:, i]
        labels = y[~np.isnan(y)]
        require(np.isfinite(labels).all() and (labels >= 0).all() and (labels <= 1).all())
        if head == 'watched':
            if not len(labels):
                sparse.append(head)
            elif metrics(candidate[:, i], y)['brier'] > metrics(raw[:, i], y)['brier']:
                # 连续头的平方误差即 MSE，不用二元 ECE 或 AUC。
                failures.append('watched.mse')
            continue
        require(set(labels) <= {0, 1})
        if len(labels) < 30 or min((labels == k).sum() for k in (0, 1)) < 5:
            sparse.append(head)
            continue
        base, after = metrics(raw[:, i], y), metrics(candidate[:, i], y)
        for name in ('ece', 'brier'):
            if after[name] > base[name] + 1e-8:
                failures.append(head + '.' + name)
        if after['auc'] < base['auc'] - 1e-6:
            failures.append(head + '.auc')
    return dict(degraded=failures, insufficient=sparse)


def check_calibration(model, test):
    """冻结参数后只做一次比较，退化或总样本不足时禁止本次候选导出。"""
    x, y, lengths = test
    with torch.no_grad():
        raw = torch.sigmoid(model.logits(x)).numpy()
        candidate = model(x).numpy()
    audits = {group: calibration_audit(raw[take], candidate[take], y.numpy()[take])
              for group, take in strata(x, lengths).items()}
    print(json.dumps(audits, sort_keys=True))
    if audits['all']['insufficient'] or any(audit['degraded'] for audit in audits.values()):
        raise ValueError("五目标校准退化或证据不足")


def strata(x, lengths):
    groups = dict(all=np.ones(len(x), dtype=bool), cold=x[:, 2].numpy() == 0, warm=x[:, 2].numpy() > 0)
    groups.update({s: lengths == s for s in ('SHORT', 'MID', 'LONG', 'UNKNOWN')})
    return groups


def report(model, arrays, data, frozen=None):
    x, y, lengths = arrays['test']
    pred = model(x).detach().numpy()
    raw = torch.sigmoid(model.logits(x)).detach().numpy()
    targets = y.numpy()
    result, audits = {}, {}
    for group, take in strata(x, lengths).items():
        if frozen:
            audits[group] = calibration_audit(raw[take], pred[take], targets[take])
            result[group] = {h: dict(raw=measure(raw[take, i], targets[take, i], h),
                                     calibrated=measure(pred[take, i], targets[take, i], h))
                             for i, h in enumerate(HEADS)}
            continue
        result[group] = {h: dict(raw=metrics(raw[take, i], targets[take, i]),
                                 calibrated=metrics(pred[take, i], targets[take, i])) for i, h in enumerate(HEADS)}
    extra = {}
    if frozen:
        selection, pin = frozen
        admitted = not audits['all']['insufficient'] and not any(g['degraded'] for g in audits.values())
        extra.update(schema=2, windows=data['windows'], heads=HEADS, policy=POLICY, selection=selection,
                     selectionSha=pin, audits=audits, admitted=admitted,
                     support={s: {h: dict(n=int(torch.isfinite(y).sum()), positive=None if h == 'watched'
                                          else int((y == 1).sum())) for h, y in zip(HEADS, a[1].T)}
                              for s, a in arrays.items()})
    return dict(state="DIAGNOSTIC_ONLY", splits={s: len(a[0]) for s, a in arrays.items()}, **extra,
                embargoed=data['embargoed'], retained=data['retained'], retentionUsers=data['retentionUsers'],
                uniqueUsers=data['uniqueUsers'], groups=result, slope=model.slope.tolist(), offset=model.offset.tolist())


def write(path, value):
    encoded = json.dumps(value, sort_keys=True, allow_nan=False, separators=(',', ':')).encode()
    with path.open('xb') as out:
        out.write(encoded)
    return sha(encoded)


def export(model, data, arrays, path, digest, frozen=None):
    path.mkdir(mode=0o700)
    evaluation = report(model, arrays, data, frozen)
    probe = torch.tensor([[0., 0., 0., 0., 0.], [.25, .5, .75, 1., 0.], [1., 1., 1., 1., 1.]])
    evaluation['probe'] = model(probe).detach().tolist()
    report_sha = write(path/'evaluation.json', evaluation)
    require((path/'evaluation.json').stat().st_size <= 262144)
    target = path/'objectives.onnx' if evaluation.get('admitted', True) else path/'diagnostic.onnx'
    x = arrays['test'][0][:7]
    kwargs = {'dynamo': False} if 'dynamo' in inspect.signature(torch.onnx.export).parameters else {}
    torch.onnx.export(model, (x,), str(target), opset_version=17, input_names=['dense'], output_names=['conditional'],
                      dynamic_axes={'dense': {0: 'N'}, 'conditional': {0: 'N'}}, **kwargs)
    if frozen:
        import onnx
        graph = onnx.load(target)
        onnx.helper.set_model_props(graph, dict(calibration='conditional-logit-v2', selection=frozen[1], policy=POLICY))
        onnx.save(graph, target)
    options = ort.SessionOptions()
    options.intra_op_num_threads = 1
    options.inter_op_num_threads = 1
    runtime = ort.InferenceSession(str(target), sess_options=options, providers=['CPUExecutionProvider'])
    batches = {}
    for batch in (x[:1], x[:3], x, arrays['test'][0], probe):
        result, = runtime.run(None, {'dense': batch.numpy()})
        require(result.shape == (len(batch), 5) and np.isfinite(result).all() and (result >= 0).all()
                and (result <= 1).all() and np.max(abs(model(batch).detach().numpy()-result)) < 2e-6)
        if frozen and data['source'] == 'SANDBOX' and batch is not probe:
            batches[str(len(batch))] = dict(dense=batch.tolist(), expected=model(batch).detach().tolist(),
                                            maxError=np.max(abs(model(batch).detach().numpy()-result), axis=0).tolist())
    if batches:
        write(path/'parity.json', batches)
    if not evaluation.get('admitted', True):
        raise ValueError("五目标校准退化或证据不足，拒绝本次候选")
    manifest = {key: data[key] for key in ('dataset', 'scope', 'source', 'features', 'observations', 'targets')}
    manifest.update(schema=1, samples=digest, model=sha(target.read_bytes()), report=report_sha, order=ORDER,
                    heads=HEADS, calibration="conditional-logit-v1", weights=WEIGHTS, repeatPenalty=.1,
                    fatiguePenalty=.08, categoryLimit=2, scene="feed")
    if frozen:
        manifest.update(schema=2, calibration='conditional-logit-v2', policy=POLICY, selection=frozen[1])
    pin = write(path/'objectives.json', manifest)
    print("OBJECTIVE manifest", pin, "test", evaluation['splits']['test'])


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--samples', type=Path, required=True)
    parser.add_argument('--sha256', required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--check-calibration', action='store_true',
                        help='仅供合成回归，对比原始和校准分数，失败时不生成候选。默认仍按 v1 复现历史')
    args = parser.parse_args()
    data, arrays = read(args.samples, args.sha256)
    if args.check_calibration:
        require(data['source'] == 'SANDBOX')
    if data['schema'] == 2:
        model, selection, pin = freeze(*(arrays[key] for key in FOUR[:3]))
        print('FROZEN', pin, flush=True)
        export(model, data, arrays, args.output, args.sha256, (selection, pin))
        return
    model = fit(arrays)
    if args.check_calibration:
        check_calibration(model, arrays['test'])
    export(model, data, arrays, args.output, args.sha256)


if __name__ == '__main__':
    main()
