#!/usr/bin/env python3
"""冻结一次 release-v1 巡检计划，只生成本地受控文件，不连接数据库或注册调度。"""
import argparse
import hashlib
import json
from pathlib import Path
import re
import time
import uuid


def require(value, message='输入不符合巡检契约'):
    if not value:
        raise ValueError(message)


def read(path):
    require(path.is_file() and not path.is_symlink() and path.stat().st_size <= 65536)
    return path.read_bytes()


def unique(pairs):
    result = {}
    for k, v in pairs:
        require(k not in result, '快照中包含重复字段')
        result[k] = v
    return result


def digest(data):
    return hashlib.sha256(data).hexdigest()


def freeze(directory, value):
    data = json.dumps(value, sort_keys=True, allow_nan=False, separators=(',', ':')).encode()
    require(len(data) <= 65536)
    target = directory / (digest(data) + '.json')
    try:
        with target.open('xb') as stream:
            stream.write(data)
    except FileExistsError:
        require(read(target) == data, '原文件与引用摘要不符，不允许覆写')
    return digest(data)


def prepare(a):
    for name in (a.scope, a.target):
        require(re.fullmatch(r'[a-zA-Z0-9_-]{1,48}', name))
    scope, generation = a.feature_release.split(':')
    require(scope == a.scope and str(uuid.UUID(generation)) == generation)
    require(0 < a.revision <= 2147483647)
    manifest = read(a.feature_manifest).rstrip(b'\r\n')
    fields = manifest.decode('ascii').split('|')
    counts = {'v2': 5, 'v3': 11, 'v4': 12}
    version = fields[0]
    require(version in counts)
    n = counts[version]
    require(len(fields) == 2 + n + (3 if version == 'v4' else 1))
    require(all(re.fullmatch('[1-9][0-9]{0,11}', value) for value in fields[2:2+n]))
    require(all(re.fullmatch('[a-f0-9]{64}', value) for value in fields[2+n:] + [fields[1]]))
    require(0 < int(fields[2]) <= a.window <= int(time.time()))
    observations = fields[-3] if version == 'v4' else 'none'
    require(a.output.is_absolute() and not a.output.is_symlink())
    for value in (a.vector_version, a.recall_version, a.rank_sha256):
        require(value == 'none' or re.fullmatch('[0-9a-f]{64}', value))
    a.output.mkdir(mode=0o700, parents=True, exist_ok=True)
    runtime = 'none'
    if a.runtime:
        snapshot = json.loads(read(a.runtime), object_pairs_hook=unique)
        if 'execution' in snapshot:
            snapshot = snapshot['execution']
        require(set(snapshot) == {'schemaVersion', 'instance', 'scope', 'featureRelease', 'rankSha', 'from',
                                  'observedAt', 'members', 'ready', 'requested', 'adopted', 'fallback', 'lanes'})
        require(snapshot['scope'] == scope and snapshot['featureRelease'] == a.feature_release
                and snapshot['rankSha'] == a.rank_sha256 != 'none' and snapshot['schemaVersion'] == 1)
        require(0 < snapshot['from'] <= snapshot['observedAt'] <= a.window)
        require(all(set(row) == {'requested', 'onTime', 'returned', 'unique'} for row in snapshot['lanes'].values()))
        runtime = freeze(a.output, snapshot)
    return freeze(a.output, dict(schemaVersion=1, pipeline='RELEASE_AUDIT', scope=scope, target=a.target,
                                 businessWindow=a.window, revision=a.revision, policy='release-v1', datasetId=fields[1],
                                 cutoff=int(fields[2]), featureRelease=a.feature_release, featureSha=digest(manifest),
                                 observationsSha=observations, vectorVersion=a.vector_version,
                                 recallVersion=a.recall_version, rankSha=a.rank_sha256, runtimeSha=runtime))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--scope', required=True)
    parser.add_argument('--target', required=True)
    parser.add_argument('--window', required=True, type=int, help='本次业务窗口截止 Unix 秒')
    parser.add_argument('--revision', type=int, default=1)
    parser.add_argument('--feature-release', required=True)
    parser.add_argument('--feature-manifest', type=Path, required=True, help='Redis 清单原文，仅去除行尾换行符')
    parser.add_argument('--vector-version', default='none')
    parser.add_argument('--recall-version', default='none')
    parser.add_argument('--rank-sha256', default='none')
    parser.add_argument('--runtime', type=Path, help='已核权的当前 readiness 或其 execution 段')
    parser.add_argument('--output', type=Path, required=True)
    try:
        print(prepare(parser.parse_args()))
    except (OSError, ValueError, TypeError, KeyError, AttributeError):
        parser.error('计划或关联快照校验失败，请核查输入范围、版本和目标目录')


if __name__ == '__main__':
    main()
