"""用本机 MovieLens 和已训练模型做只读输入核对。临时清单不可作为发布批准。"""
import argparse
import collections
import csv
import hashlib
import json
import math
import os
import re
import uuid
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


def prepare(project, temp, scope="isolated", vector="none"):
    data = project / 'recsys-offline/data/ml-latest-small'
    model = temp / 'model'
    model.mkdir()
    source = project / 'recsys-rank/src/main/resources/model'
    for name in ('model.onnx', 'feature_order.json'):
        shutil.copyfile(source / name, model / name)
    cutoff, dataset, scores = reference(data, model / 'model.onnx')
    files = [{'path': 'model/' + p.name, 'sha256': digest(p)} for p in sorted(model.iterdir())]
    manifest = temp / 'manifest.json'
    manifest.write_text(json.dumps(dict(schemaVersion=1, scope=scope, host='rec-engine',
        bundleId='local-verification', featureVersion='dense-v5', datasetId=dataset,
        vectorVersion=vector, codeRevision='local', strategies=[dict(code='onnx', required=True,
        files=files, probeRef='independent-csv')])), encoding='utf8')
    return cutoff, dataset, scores, manifest, model


def export_probe(project, directory, release, features, vector):
    """把独立参考分与部署版本一起固定。不给未指定的共享环境选择数据。"""
    scope, generation = release.split(':')
    if not (re.fullmatch(r'[A-Za-z0-9_-]{1,48}', scope) and str(uuid.UUID(generation)) == generation
            and (vector == 'none' or re.fullmatch(r'[a-f0-9]{64}', vector))):
        raise ValueError('范围、发布编号或向量版本格式不正确')
    if directory.exists() or directory.is_symlink():
        raise ValueError('只允许导出至新目录')
    raw = features.read_text(encoding='utf8').rstrip('\n')
    parts = raw.split('|')
    with tempfile.TemporaryDirectory(dir=directory.parent) as work:
        temp = Path(work) / 'rank'
        temp.mkdir()
        cutoff, dataset, scores, manifest, model = prepare(project, temp, scope, vector)
        if not (parts[:3] == [parts[0], dataset, str(cutoff)] and parts[0] in ('v2', 'v3', 'v4')
                and re.fullmatch(r'[0-9a-f]{64}', parts[-1])):
            raise ValueError('特征清单的数据集、截点或摘要不符')
        expected = [dict(item=i, score=float(score)) for i, score in enumerate(scores.split(','), 1)]
        probe = dict(schemaVersion=1, scope=scope, dataset=dataset, release=release,
                     featureDigest=hashlib.sha256(raw.encode()).hexdigest(), manifest=digest(manifest),
                     artifact=digest(model / 'model.onnx'), probeRef='independent-csv', user=1, expected=expected)
        path = temp / 'probe.json'
        path.write_text(json.dumps(probe, sort_keys=True, separators=(',', ':')), encoding='utf8')
        pin = digest(path)
        if directory.exists() or directory.is_symlink():
            raise ValueError('输出目录已存在')
        temp.rename(directory)
        print('模型清单摘要', probe['manifest'], '参考文件摘要', pin)


def require_fresh_report(report, old):
    suite = ET.parse(report).getroot()
    if (report.stat().st_mtime_ns == old or suite.get('tests') != '1'
            or any(suite.get(k) != '0' for k in ('skipped', 'failures', 'errors'))):
        raise RuntimeError('本次未完成指定测试')
    return suite


def verify(project, temp):
    cutoff, dataset, scores, manifest, model = prepare(project, temp)
    data = project / 'recsys-offline/data/ml-latest-small'
    env = dict(os.environ, PROBE_DATA=str(data), PROBE_CUTOFF=str(cutoff), PROBE_DATA_ID=dataset,
               PROBE_BUNDLE=str(temp), PROBE_MODEL=digest(model / 'model.onnx'),
               PROBE_MANIFEST=digest(manifest), PROBE_REFERENCE=scores)
    report = ROOT / 'recsys-offline/target/surefire-reports/TEST-com.recsys.offline.LocalServingIT.xml'
    old = report.stat().st_mtime_ns if report.exists() else None
    subprocess.run(['mvn', '-B', '-pl', 'recsys-offline,recsys-rec-engine', '-am', 'package',
                    '-Dtest=LocalServingIT,ServingBundleTest,AdLaneTest,RankEvidenceTest',
                    '-Dsurefire.failIfNoSpecifiedTests=false'], check=True, env=env, cwd=ROOT)
    require_fresh_report(report, old)
    jar, = (ROOT / 'recsys-rec-engine/target').glob('recsys-rec-engine-*.jar')
    subprocess.run(['python3', 'scripts/verify-serving-bundle.py', '--jar', jar,
                    '--directory', temp, '--sha256', digest(manifest)], check=True, cwd=ROOT)
    print('仅隔离核验通过', dataset, flush=True)


def snapshot_offline_jar(temp):
    """测试包含多个独立 JVM，固定同一份离线包，避免后续 Maven 打包覆盖运行中的文件。"""
    offline, = (ROOT / 'recsys-offline/target').glob('recsys-offline-*.jar')
    return str(shutil.copyfile(offline, temp / 'offline.jar'))


def verify_admission(project, temp):
    """双实例共享本次测试创建的固定特征代，覆盖热榜损坏和恢复。"""
    rank = temp / 'rank'
    rank.mkdir()
    cutoff, dataset, scores, manifest, model = prepare(project, rank, scope='local48')
    env = dict(os.environ, PROBE_DATA=str(project / 'recsys-offline/data/ml-latest-small'),
               PROBE_CUTOFF=str(cutoff), PROBE_DATA_ID=dataset, PROBE_BUNDLE=str(rank),
               PROBE_MODEL=digest(model / 'model.onnx'), PROBE_MANIFEST=digest(manifest), PROBE_REFERENCE=scores)
    subprocess.run(['mvn', '-B', '-pl', 'recsys-offline', '-am', 'package', '-DskipTests'],
                   check=True, env=env, cwd=ROOT)
    env['BATCH2_OFFLINE_JAR'] = snapshot_offline_jar(temp)
    report = ROOT / 'recsys-rec-engine/target/surefire-reports/TEST-com.recsys.recengine.experiment.LocalRankAdmissionIT.xml'
    old = report.stat().st_mtime_ns if report.exists() else None
    subprocess.run(['mvn', '-B', '-pl', 'recsys-rec-engine', '-am', 'test', '-Dtest=LocalRankAdmissionIT',
                    '-Dprobe.isolatedAdmission=true', '-Dsurefire.failIfNoSpecifiedTests=false'],
                   check=True, env=env, cwd=ROOT)
    require_fresh_report(report, old)
    print('隔离双实例准入及热榜恢复通过', dataset)


def verify_gateway(project, temp, feedback=False, kafka=False, delayed=False, warmup=False, hot_read=False):
    """只在本次容器中导入评分，运行实际网关 JAR 和引擎应用上下文。"""
    from check_local_recall import export
    rank = temp / 'rank'
    rank.mkdir()
    cutoff, dataset, _, manifest, model = prepare(project, rank, scope='local48')
    recall = temp / 'recall'
    export(project, recall, 'local48')
    env = dict(os.environ, PROBE_DATA=str(project / 'recsys-offline/data/ml-latest-small'),
               PROBE_CUTOFF=str(cutoff), PROBE_DATA_ID=dataset, PROBE_BUNDLE=str(rank), PROBE_RECALL_DIR=str(recall),
               PROBE_MODEL=digest(model / 'model.onnx'), PROBE_MANIFEST=digest(manifest),
               NACOS_DISCOVERY='false', NACOS_ADDR='127.0.0.1:1')
    modules = 'recsys-gateway,recsys-offline' + (',recsys-behavior' if feedback else '')
    subprocess.run(['mvn', '-B', '-pl', modules, '-am', 'package',
                    '-DskipTests'], check=True, env=env, cwd=ROOT)
    gateway, = (ROOT / 'recsys-gateway/target').glob('recsys-gateway-*.jar')
    env['BATCH2_OFFLINE_JAR'] = snapshot_offline_jar(temp)
    report = ROOT / 'recsys-rec-engine/target/surefire-reports/TEST-com.recsys.recengine.LocalGatewayServingIT.xml'
    old = report.stat().st_mtime_ns if report.exists() else None
    command = ['mvn', '-B', '-pl', 'recsys-rec-engine', '-am', 'test', '-Dtest=LocalGatewayServingIT',
               '-Dsurefire.failIfNoSpecifiedTests=false',
               '-Dprobe.gateway=' + str(gateway)]
    if warmup:
        command.append('-Dprobe.warmup=true')
    if hot_read:
        # 从实际覆盖文件取值，不在验证脚本复制另一份配置。只传递热门读取相关变量。
        config = subprocess.check_output(['docker', 'compose', '-f', 'docker/compose.hot-read.yml',
                                          'config', '--no-consistency', '--format', 'json'], cwd=ROOT, timeout=20)
        settings = json.loads(config)['services']['rec-engine']['environment']
        if not settings or not all(key.startswith('RECSYS_RECALL_CACHEBUDGET_')
                                   or key == 'RECSYS_RECALL_PARALLEL_ENABLED' for key in settings):
            raise ValueError('热门读取覆盖文件包含无关配置')
        env.update(settings)
        command.append('-Dprobe.hotRead=true')
    if delayed:
        command.append('-Dprobe.delayed=true')
    if kafka:
        command.append('-Dprobe.kafka=true')
    command.append('-Drecsys.behavior.seen-source=' + ('replica' if kafka else 'db'))
    if feedback:
        from check_gateway_feedback import run_feedback
        behavior, = (ROOT / 'recsys-behavior/target').glob('recsys-behavior-*.jar')
        run_feedback(command, env, behavior, temp)
    else:
        subprocess.run(command, check=True, env=env, cwd=ROOT)
    suite = require_fresh_report(report, old)
    if warmup and '召回索引预热完成 elapsedMs=' not in ''.join(suite.itertext()):
        raise RuntimeError('未确认发布版召回索引预热完成')
    if feedback and 'GATEWAY_CLICK clickMs=' not in ''.join(suite.itertext()):
        raise RuntimeError('本轮测试没有执行登录点击流程')
    if kafka and 'GATEWAY_LIVE offset=1' not in ''.join(suite.itertext()):
        raise RuntimeError('本轮未确认 Kafka 消费与副本更新')
    if delayed and any('GATEWAY_LAG phase=' + phase not in ''.join(suite.itertext())
                       for phase in ('accepted', 'queued')):
        raise RuntimeError('未验证受理后和 Kafka 积压时的刷新')
    print('隔离网关核验通过', dataset, env['PROBE_MODEL'], flush=True)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--project', type=Path, default=ROOT)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument('--delayed-feedback', action='store_true', help='对照点击刚受理、Kafka 积压及消费完成后的三次刷新')
    mode.add_argument('--kafka-feedback', action='store_true', help='验证可靠行为发件箱、Kafka LIVE 消费和副本过滤')
    mode.add_argument('--feedback', action='store_true', help='经独立 Casdoor 登录后验证 HTTP 点击、幂等和下一页过滤')
    mode.add_argument('--admission', action='store_true', help='从原始评分构建独立特征代并验证双实例准入和热榜故障恢复')
    mode.add_argument('--gateway', action='store_true', help='用网关和引擎核对实际排序、交付及曝光归因')
    mode.add_argument('--export', type=Path, help='在新目录导出仅供隔离核验的模型与独立参考分')
    parser.add_argument('--hot-read', action='store_true', help='使用热门读取 Compose 配置并核验 HOT 实际返回候选')
    parser.add_argument('--warmup', action='store_true', help='网关测试启动时只读预热已发布的四路索引')
    parser.add_argument('--feature-release')
    parser.add_argument('--feature-manifest', type=Path)
    parser.add_argument('--vector-version', default='none')
    args = parser.parse_args()
    if (args.warmup or args.hot_read) and not (args.gateway or args.feedback or args.kafka_feedback or args.delayed_feedback):
        parser.error('--warmup 和 --hot-read 只用于网关或反馈验证')
    if args.export is not None:
        if not args.feature_manifest or not args.feature_release:
            parser.error('导出时必须提供 --feature-release 和 --feature-manifest')
        export_probe(args.project.resolve(), args.export.absolute(), args.feature_release,
                     args.feature_manifest, args.vector_version)
    else:
        if args.feature_release or args.feature_manifest or args.vector_version != 'none':
            parser.error('额外版本参数只用于导出')
        with tempfile.TemporaryDirectory() as directory:
            kafka = args.kafka_feedback or args.delayed_feedback
            if args.admission:
                verify_admission(args.project.resolve(), Path(directory))
            elif args.gateway or args.feedback or kafka:
                verify_gateway(args.project.resolve(), Path(directory), args.feedback or kafka, kafka, args.delayed_feedback, args.warmup, args.hot_read)
            else:
                verify(args.project.resolve(), Path(directory))
