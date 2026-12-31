#!/usr/bin/env python3
"""以真实分片建表和受限合成快照复验 DFM 的两个评分入口。不能用于线上验收。"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import xml.etree.ElementTree as et

from check_cvr_rollout import verify

ROOT = Path(__file__).resolve().parents[1]


def mvn(module, tests, output, phase, offline, *props):
    command = ['mvn', '-B', '-DuseFilter=true'] + (['-o'] if offline else [])
    command.extend(['-pl', module, '-am', 'test', '-Dsurefire.failIfNoSpecifiedTests=false',
                    '-Dtest=' + ','.join(tests), *props])
    # 只输出汇总与日志位置，不把内部运行参数、数据库或命令记录带到报告。
    with (output / (phase + '.log')).open('xb') as logs:
        status = subprocess.run(command, cwd=ROOT, stdout=logs, stderr=subprocess.STDOUT).returncode
    if status:
        raise RuntimeError(f'{phase} 测试失败，请检查隔离目录日志')
    for name, location in tests.items():
        files = list((ROOT / location / 'target/surefire-reports').glob(f'TEST-*.{name}.xml'))
        if len(files) != 1:
            raise RuntimeError('缺少唯一测试报告 ' + name)
        report = et.parse(files[0]).getroot()
        if int(report.get('tests', '0')) < 1 or any(int(report.get(key)) for key in ('failures', 'errors', 'skipped')):
            raise RuntimeError('必跑测试不完整 ' + name)


def check(output, revision, offline, expanded=False):
    output.mkdir(mode=0o700, parents=True, exist_ok=False)
    samples = output / 'samples'
    model = output / 'bundle'
    metrics = output / 'metrics'
    mvn('recsys-offline', {'FrozenAdCvrPostgresTest': 'recsys-offline'}, output, 'freeze', offline,
        ('-Dbatch2.cvr=' if expanded else '-Dcvr.test.samples=') + str(samples))
    meta = json.loads((samples / 'manifest.json').read_bytes())
    if meta['mode'] != 'SYNTHETIC':
        raise RuntimeError('只允许合成输入')
    if expanded:
        from batch2_cvr import audit
        audit(samples)
    with (output / 'train.log').open('xb') as logs:
        rc = subprocess.run([sys.executable, '-B', 'recsys-offline/train/train_dfm.py',
                             '--samples-dir', str(samples), '--output', str(model), '--code-revision', revision,
                             '--min-per-class', '100' if expanded else '1', '--max-valid-nll', '10', '--epochs', '8' if expanded else '2'],
                            cwd=ROOT, env=dict(os.environ, OMP_NUM_THREADS='1', OPENBLAS_NUM_THREADS='1'),
                            stdout=logs, stderr=subprocess.STDOUT).returncode
    if rc:
        raise RuntimeError('合成训练或导出不通过')
    raw = (model / 'manifest.json').read_bytes()
    bundle = hashlib.sha256(raw).hexdigest()
    manifest = json.loads(raw)
    if manifest['dataset'] != meta or manifest['mode'] != 'SYNTHETIC':
        raise RuntimeError('模型与快照不符')
    mvn('recsys-ad-serving', {'DfmCvrServiceTest': 'recsys-ad', 'SearchAdsCvrTest': 'recsys-rec-engine',
                               'IsolatedCvrHostsIT': 'recsys-ad-serving'}, output, 'hosts', offline,
        '-Ddfm.test.bundle=' + str(model), '-Ddfm.host.output=' + str(metrics),
        '-Dbatch2.repeat=' + str(expanded).lower())
    count = 200 if expanded else 2
    for mode in ('in-process', 'grpc'):
        before = ''
        for idx, pin in enumerate(('none', bundle, 'none')):
            after = (metrics / f'{mode}-{idx}.prom').read_text()
            verify(before, after, mode, pin, 'false', 'false', count)
            before = after
    result = {'scope': 'SYNTHETIC_ONLY', 'samplesSha256': meta['samplesSha256'], 'quality': meta['quality'],
              'bundle': bundle, 'metrics': manifest['metrics'], 'probe': manifest['probe'],
              'candidatesPerHost': {'off': count, 'dfm': count, 'rollback': count}}
    with (output / 'result.json').open('x') as report:
        json.dump(result, report, sort_keys=True, allow_nan=False)
    print(json.dumps(result, sort_keys=True, allow_nan=False))


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--offline', action='store_true', help='仅用本地 Maven 仓库')
    args = parser.parse_args()
    revision = subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=ROOT, text=True).strip()
    check(args.output.resolve(), revision, args.offline)
