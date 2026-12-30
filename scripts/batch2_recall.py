"""04 在固定 MovieLens small 和已复核召回包上独立计算四路参考结果。"""
import argparse
from collections import defaultdict
import hashlib
import json
import math
import os
from pathlib import Path
import random

import numpy as np
import onnxruntime as ort

from check_local_recall import read_csv, require, vectors

PIN = '369f5459eb0bed9c0ed52dde88bdfe8a3cb2c728fd20f8350f212ebb2b4c3f14'
DATA = '30475b0983e793953d9cc179b3d1898509f5d43bea59a42acb01e19963810bf8'


def freeze(bundle, data):
    manifest = (bundle / 'manifest.json').read_bytes()
    require(hashlib.sha256(manifest).hexdigest() == PIN, '召回包不匹配')
    for name, wanted in json.loads(manifest)['files'].items():
        require(hashlib.sha256((bundle / name).read_bytes()).hexdigest() == wanted, '制品不匹配 ' + name)
    digest = hashlib.sha256(b'movielens-small-v1/1537799250')
    for file in ('movies.csv', 'ratings.csv'):
        digest.update(hashlib.sha256((data / file).read_bytes()).digest())
    require(digest.hexdigest() == DATA, '数据集不匹配')


def cohort(data):
    histories = defaultdict(list)
    for u, i, rating, ts in read_csv(data / 'ratings.csv', ['userId', 'movieId', 'rating', 'timestamp']):
        rows = histories[int(u)]
        if float(rating) >= 4 and int(ts) <= 1537799250:
            rows.append((int(ts), int(i)))
    strata = defaultdict(list)
    for u, rows in sorted(histories.items()):
        n = len(set(i for _, i in rows))
        strata[sum(n >= t for t in (1, 5, 20, 100))].append(u)
    rng = random.Random(20261230)
    for group, users in sorted(strata.items()):
        rng.shuffle(users)
        for u in users[:20]:
            yield group, u, [i for _, i in sorted(histories[u])]


def exact(index):
    ids = np.array(sorted(index))
    matrix = np.array([index[i] for i in ids], dtype=np.float64)
    matrix /= np.linalg.norm(matrix, axis=1)[:, None]

    def search(queries):
        q = np.atleast_2d(queries).astype(np.float64)
        scores = (matrix @ (q / np.linalg.norm(q, axis=1)[:, None]).T).max(axis=1)
        require(np.isfinite(scores).all(), '非法分数')
        return [[int(ids[i]), float(scores[i])] for i in np.argsort(-scores, kind='stable')[:20]]
    return search


def session(path):
    options = ort.SessionOptions()
    options.intra_op_num_threads = 1
    model = ort.InferenceSession(path.read_bytes(), options, providers=['CPUExecutionProvider'])
    name = model.get_inputs()[0].name
    return lambda xs: model.run(None, {name: np.asarray(xs, dtype=np.int64)})[0]


def decoder(bundle, schema):
    codes, lookup = {}, defaultdict(list)
    for row in read_csv(bundle / 'item_semantic_id.csv', ['item_id', 'c0', 'c1', 'c2']):
        item, *code = map(int, row)
        codes[item] = code
        for n in range(1, 4):
            lookup[tuple(code[:n])].append(item)
    infer = session(bundle / 'tiger.onnx')
    base, size = schema['code_token_base'], schema['codes']

    def predict(history):
        recent = history[-schema['max_hist']:]
        prefix = [base + k * size + c for i in recent for k, c in enumerate(codes.get(i, []))]
        beams = [(0., prefix + [schema['bos']], ())]
        for k in range(3):
            start = base + k * size
            scores = infer([tokens for _, tokens, _ in beams])[:, -1, start:start + size].astype(np.float64)
            require(np.isfinite(scores).all(), 'TIGER 非有限输出')
            scores -= np.logaddexp.reduce(scores, axis=1)[:, None]
            candidates = [(prev + float(s), tokens + [start + c], path + (c,))
                          for (prev, tokens, path), row in zip(beams, scores) for c, s in enumerate(row)]
            beams = sorted(candidates, key=lambda x: -x[0])[:8]
        best = {}
        for logp, _, code in beams:
            while code and not lookup.get(code):
                code = code[:-1]
            for i in sorted(lookup.get(code, []))[:20]:
                if i not in recent:
                    best[i] = max(best.get(i, 0.), math.exp(logp))
        return sorted(best.items(), key=lambda x: (-x[1], x[0]))
    return predict


def generate(bundle, data):
    freeze(bundle, data)
    movies = {int(r[0]) for r in read_csv(data / 'movies.csv', ['movieId', 'title', 'genres'])}
    def schema(name):
        return json.loads((bundle / (name + '_schema.json')).read_text())
    user_model = session(bundle / 'user_tower.onnx')
    mind_model = session(bundle / 'mind_user.onnx')
    tower = exact(vectors(bundle / 'item_tower.csv', movies))
    mind = exact(vectors(bundle / 'mind_item_embedding.csv', movies, schema('mind'), 'item_id'))
    graph = exact(vectors(bundle / 'graph_item_embedding.csv', movies, schema('lightgcn')))
    profiles = vectors(bundle / 'graph_user_embedding.csv', range(1, 611), schema('lightgcn'))
    vocab = {int(i): int(idx) for i, idx in read_csv(bundle / 'mind_item_vocab.csv', ['item_id', 'item_idx'])}
    tiger = decoder(bundle, schema('tiger'))
    length = schema('mind')['max_history']
    buckets = schema('tower')['user_buckets']
    output = []
    for group, u, history in cohort(data):
        encoded = ([0] * length + [vocab.get(i, 0) for i in history])[-length:]
        output.append(dict(group=group, user=u, history=history,
                           tower=tower(user_model([[u % buckets]])[0]),
                           mind=mind(mind_model([encoded])[0]) if any(encoded) else [],
                           graph=graph(profiles[u]) if u in profiles else [], tiger=tiger(history)))
    freeze(bundle, data)
    require(len(output) == len({r['user'] for r in output}) and len(output) > 20, '用户分母异常')
    return output


if __name__ == '__main__':
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    for opt in ('bundle', 'data', 'output'):
        parser.add_argument('--' + opt, type=Path, required=True)
    args = parser.parse_args()
    rows = generate(args.bundle, args.data)
    with args.output.open('x') as out:
        json.dump(rows, out, allow_nan=False)
    print('分层样本量', [sum(r['group'] == i for r in rows) for i in range(5)])
