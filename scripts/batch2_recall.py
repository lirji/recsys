"""04 在固定 MovieLens small 和已复核召回包上独立计算四路参考结果。"""
import argparse
from collections import defaultdict
import hashlib
import json
import math
import os
from pathlib import Path
import random

import signal
import subprocess
import sys

PROJECT = Path(__file__).resolve().parents[1]


def require(ok, message):
    if not ok:
        raise ValueError(message)


def read_csv(*args):
    from check_local_recall import read_csv as reader
    return reader(*args)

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
    import numpy as np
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
    import numpy as np
    import onnxruntime as ort
    options = ort.SessionOptions()
    options.intra_op_num_threads = 1
    model = ort.InferenceSession(path.read_bytes(), options, providers=['CPUExecutionProvider'])
    name = model.get_inputs()[0].name
    return lambda xs: model.run(None, {name: np.asarray(xs, dtype=np.int64)})[0]


def decoder(bundle, schema):
    import numpy as np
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
    from check_local_recall import vectors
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


SCENARIOS = {
    '04/cohort': dict(requires=[], fault=None),
    '04/reference': dict(requires=['04/cohort'], fault=None),
    '04/bad-bundle': dict(requires=['04/reference'], fault='RECALL_BUNDLE'),
}
CHANNELS = ('tower', 'mind', 'graph', 'tiger')
# 先由冻结数据和独立参考程序生成，再运行 Java 探针。固定顺序防止同时删改两端。
COHORT = '6c6213c0ef31a14672d3749d8a245dff25f21fefbc0f18795342745376932cc6'
ORDER = '78ba605581deade1e9d0746f2f9f84b979873f989b3679da36fc1762fb17afb5'


def digest(value):
    return hashlib.sha256(json.dumps(value, separators=(',', ':'), allow_nan=False).encode()).hexdigest()


def owner(resources):
    return digest([resources['revision'], resources['runId'], resources['scope']])


def remaining_case(resources, rows):
    label = 'recsys.batch2.rank=' + owner(resources)
    containers = subprocess.check_output(['docker', 'ps', '-aq', '--no-trunc', '--filter', 'label='+label],
                                         text=True, timeout=20).splitlines()
    processes = subprocess.check_output(['ps', '-axo', 'pid=,command='], text=True, timeout=10)
    return containers + [p.split()[0] for p in processes.splitlines() if '-D'+label in p]


def launch(root, resources, name, command, **extra):
    env = {k: os.environ[k] for k in ('HOME', 'PATH', 'JAVA_HOME', 'LANG', 'TMPDIR', 'USER') if k in os.environ}
    env.update(BATCH2_OWNER=owner(resources), PYTHONDONTWRITEBYTECODE='1',
               JAVA_TOOL_OPTIONS='-XX:ActiveProcessorCount=2 -Xmx768m', VECLIB_MAXIMUM_THREADS='1',
               OPENBLAS_NUM_THREADS='1', NACOS_ADDR='127.0.0.1:1', NACOS_DISCOVERY='false',
               SPRING_CLOUD_NACOS_CONFIG_ENABLED='false', **extra)
    with (root / (name+'.log')).open('xb') as log:
        child = subprocess.Popen(command, cwd=PROJECT, stdout=log, stderr=log, start_new_session=True, env=env)
        try:
            require(child.wait(timeout=900) == 0, '执行失败 '+name)
        finally:
            if child.poll() is None:
                os.killpg(child.pid, signal.SIGTERM)
                try:
                    child.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    os.killpg(child.pid, signal.SIGKILL)
                    child.wait()


def maven(root, resources, module, test=None, **env):
    options = ['mvn', '-o', '-B', '-am', '-pl', module, '-Dmaven.repo.local='+str(resources['m2']),
               '-Drecsys.batch2.rank='+owner(resources), '-Djacoco.skip=true']
    if test:
        options += ['test', '-Dtest='+test, '-Dsurefire.failIfNoSpecifiedTests=false']
    else:
        options += ['package', '-DskipTests']
    launch(root, resources, test or 'package', options, **env)


def run_case(key, root, resources, emit):
    spec = SCENARIOS[key]
    data = Path(resources['data'])
    bundle, ratings = data/'recall', data/'ml-latest-small'
    python = resources.get('rankPython') or sys.executable
    if not (bundle/'manifest.json').is_file() or not (ratings/'ratings.csv').is_file():
        emit('blocked', dict(reason='RECALL_INPUTS_MISSING'))
        return
    freeze(bundle, ratings)
    reference, observed = root/'reference.json', root/'channels.json'
    launch(root, resources, 'freeze', [python, '-B', Path(__file__).resolve(), '--bundle', bundle,
                                       '--data', ratings, '--output', reference])
    expected = json.loads(reference.read_bytes())
    emit('ready', dict(target=PIN, dataset=DATA, cutoff=1537799250, reference=expected))
    maven(root, resources, 'recsys-offline')
    jar, = (PROJECT/'recsys-offline/target').glob('recsys-offline-*.jar')
    maven(root, resources, 'recsys-rec-engine', 'RecallCohortIT',
          BATCH2_MODE=key.split('/')[1], BATCH2_CHANNELS=observed, BATCH2_COHORT=reference,
          PROBE_RECALL_DIR=bundle, BATCH2_DATA=ratings, BATCH2_OFFLINE_JAR=jar)
    actual = json.loads(observed.read_bytes())
    freeze(bundle, ratings)
    if spec['fault']:
        emit('fault', dict(target=PIN, fault=spec['fault'], effective=actual['damaged']['tower'] == [],
                           damaged=actual.pop('damaged'), rejected=actual.pop('rejected')))
        after = actual.pop('after')
    emit('observed', dict(target=PIN, **actual))
    if spec['fault']:
        emit('disabled', dict(target=PIN, effective=False, restored=after))
        emit('recovered', dict(target=PIN, healthy=after == actual['before'], users=len(actual['channels'])))
    with (root/'channels.jsonl').open('x') as stream:
        for channel in actual['channels']:
            print(json.dumps(channel, allow_nan=False), file=stream)
    with (root/'recall-diff.json').open('x') as out:
        json.dump(diff(expected, actual['channels']), out)


def diff(expected, channels):
    result = []
    require(not channels or len(channels)==len(expected), '用户分母不符')
    for ref, got in zip(expected, channels):
        require(got['user'] == ref['user'], '用户错位')
        for route in CHANNELS:
            left, right = ref[route], got[route]
            a, b = [[i for i, _ in pairs] for pairs in (left, right)]
            require(len(a) == len(set(a)) and a == b, '顺序或数量不符')
            error = max((abs(x-y) for (_, x), (_, y) in zip(left, right)), default=0.)
            require(error <= 1e-5 and all(math.isfinite(s) for _, s in right), '相似度不符')
            result.append(dict(user=ref['user'], route=route, n=len(a), first=b[:1], error=error,
                               overlap=len(set(a) & set(b)), missing=sorted(set(a)-set(b)),
                               extra=sorted(set(b)-set(a))))
    return result


def budget_matches(budget):
    # 固定样本中 MIND 与图的合法空集分别为 1、16，TIGER 即使空历史也执行 BOS。
    return budget == {'TWO_TOWER.results':67, 'TIGER.results':67,
                      'GRAPH.results':51, 'GRAPH.returned_empty':16,
                      'MULTI_INTEREST.results':66, 'MULTI_INTEREST.returned_empty':1}


def verify_case(spec, rows):
    try:
        ready = rows[0]['data']
        name = rows[0]['binding']['case']
        actual = next(r['data'] for r in rows if r['stage'] == 'observed')
        require(all(r['data']['target'] == PIN for r in rows) and ready['dataset'] == DATA
                and ready['cutoff'] == 1537799250, '输入漂移')
        ref = ready['reference']
        require(digest([[r[k] for k in ('group','user','history')] for r in ref]) == COHORT
                and digest([[[i for i,_ in r[k]] for k in CHANNELS] for r in ref]) == ORDER, '样本或顺序漂移')
        require([actual[k] for k in ('movies','positiveUsers','profiles','missing442')] == [9742,609,521,0], '导入不完整')
        probe = actual['before']
        require(probe['tower'] == [2899,3439] and 1197 in probe['graph'] and probe['tiger']
                and probe['mindBoundary'] > 0 and {1718,131724,52328,56286} <= set(probe['mind']), '探针失败')
        if name != 'cohort':
            require(len(actual['channels']) == len(ref) and budget_matches(actual['budget'])
                    and actual['complete'] == 67 and actual['overBudget'] == 0, '分母不符')
            stats = [actual[c] for c in ('TWO_TOWER','MULTI_INTEREST','GRAPH','TIGER')]
            require(all(0 < n <= 67 and 0 < unique <= primary <= raw <= total
                        for n,raw,unique,primary,total in stats)
                    and {r[-1] for r in stats} == {sum(r[3] for r in stats)}, '融合归属错误')
            diff(ref, actual['channels'])
        if name == 'bad-bundle':
            fault = rows[1]['data']
            require(fault['damaged'] == dict(probe, tower=[]) and rows[-2]['data']['restored'] == probe
                    and rows[-1]['data']['users'] == len(ref), '降级或恢复失败')
            require(fault['rejected'] == dict.fromkeys(['marker','scope','dataset'], '召回索引未发布或输入版本不一致')
                    | {'digest':'召回清单或文件校验不通过'}, '错误装载')
        require('04/'+name in SCENARIOS, '未知场景')
        return 'PASS', 'RECALL_VERIFIED'
    except (KeyError, TypeError, ValueError, IndexError, StopIteration, OverflowError):
        return 'FAIL', 'RECALL_MISMATCH'
