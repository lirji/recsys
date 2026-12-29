"""用本机 MovieLens 和已训练模型做只读输入核对。临时清单不可作为发布批准。"""
import argparse
import collections
import csv
import hashlib
import json
import math
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import xml.etree.ElementTree as ET

import numpy as np
import onnxruntime as ort

ROOT = Path(__file__).resolve().parents[1]


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def reference(data, model):
    """独立从 CSV 计算 Java 线上模型的五维输入，避免两侧复用同一份错误特征。"""
    with (data / 'movies.csv').open(encoding='utf8', newline='') as f:
        categories = {int(m['movieId']): m['genres'].split('|')[0] for m in csv.DictReader(f)}
    items, users, profile = (collections.defaultdict(list) for _ in range(3))
    cutoff = 0
    with (data / 'ratings.csv').open(encoding='utf8', newline='') as f:
        for row in csv.DictReader(f):
            uid, iid, rating = int(row['userId']), int(row['movieId']), float(row['rating'])
            items[iid].append(rating)
            users[uid].append(rating)
            if uid == 1:
                profile[categories[iid]].append(rating)
            cutoff = max(cutoff, int(row['timestamp']))
    fingerprint = hashlib.sha256(f'movielens-small-v1/{cutoff}'.encode())
    for name in ('movies.csv', 'ratings.csv'):
        fingerprint.update(bytes.fromhex(digest(data / name)))

    def rounded(value):
        return math.floor(value * 10000 + .5) / 10000

    def activity(values, idx):
        return rounded(math.log1p(len(values[idx])) / math.log1p(max(map(len, values.values()))))

    def avg(values):
        return rounded(sum(values) / len(values)) / 5

    matrix = [[activity(items, i), avg(items[i]), activity(users, 1), avg(users[1]),
               avg(profile.get(categories[i], users[1]))] for i in range(1, 6)]
    session = ort.InferenceSession(model.read_bytes(), providers=['CPUExecutionProvider'])
    scores = session.run(['probabilities'], {'input': np.array(matrix, dtype=np.float32)})[0][:, 1]
    if not np.isfinite(scores).all() or len(set(scores)) < 2:
        raise ValueError('参考分无效或全部相同')
    print('数据核对', len(categories), len(items), len(users), sum(map(len, users.values())),
          '截止秒', cutoff, '参考分', scores, flush=True)
    return cutoff, fingerprint.hexdigest(), ','.join(map(str, scores.tolist()))


def verify(project, temp):
    data = project / 'recsys-offline/data/ml-latest-small'
    model = temp / 'model'
    model.mkdir()
    source = project / 'recsys-rank/src/main/resources/model'
    for name in ('model.onnx', 'feature_order.json'):
        shutil.copyfile(source / name, model / name)
    cutoff, dataset, scores = reference(data, model / 'model.onnx')
    files = [{'path': 'model/' + p.name, 'sha256': digest(p)} for p in sorted(model.iterdir())]
    manifest = temp / 'manifest.json'
    manifest.write_text(json.dumps(dict(schemaVersion=1, scope='isolated', host='rec-engine',
        bundleId='local-verification', featureVersion='dense-v5', datasetId=dataset,
        vectorVersion='none', codeRevision='local', strategies=[dict(code='onnx', required=True,
        files=files, probeRef='independent-csv')])), encoding='utf8')
    env = dict(os.environ, PROBE_DATA=str(data), PROBE_CUTOFF=str(cutoff), PROBE_DATA_ID=dataset,
               PROBE_BUNDLE=str(temp), PROBE_MODEL=digest(model / 'model.onnx'),
               PROBE_MANIFEST=digest(manifest), PROBE_REFERENCE=scores)
    report = ROOT / 'recsys-offline/target/surefire-reports/TEST-com.recsys.offline.LocalServingIT.xml'
    old = report.stat().st_mtime_ns if report.exists() else None
    subprocess.run(['mvn', '-B', '-pl', 'recsys-offline,recsys-rec-engine', '-am', 'package',
                    '-Dtest=LocalServingIT,ServingBundleTest,AdLaneTest,RankEvidenceTest',
                    '-Dsurefire.failIfNoSpecifiedTests=false'], check=True, env=env, cwd=ROOT)
    suite = ET.parse(report).getroot()
    if (report.stat().st_mtime_ns == old or suite.get('tests') != '1'
            or any(suite.get(k) != '0' for k in ('skipped', 'failures', 'errors'))):
        raise RuntimeError('本次未完成指定测试')
    jar, = (ROOT / 'recsys-rec-engine/target').glob('recsys-rec-engine-*.jar')
    subprocess.run(['python3', 'scripts/verify-serving-bundle.py', '--jar', jar,
                    '--directory', temp, '--sha256', digest(manifest)], check=True, cwd=ROOT)
    print('仅隔离核验通过', dataset, flush=True)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--project', type=Path, default=ROOT)
    with tempfile.TemporaryDirectory() as directory:
        verify(parser.parse_args().project.resolve(), Path(directory))
