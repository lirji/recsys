"""读取当前批次的容器启动记录。任何未知归属只阻止封存，不发删除、停机或信号。"""
from pathlib import Path
import re
import subprocess
import time

START = re.compile(r'Container (\S+) is starting: (\S+)')
FULL = re.compile('[0-9a-f]{64}')
FORMAT = '{{.Id}} {{.State.Status}} {{.Config.Image}} {{index .Config.Labels "org.testcontainers.sessionId"}}'


def inventory(log: Path):
    if log.is_symlink() or not log.is_file():
        raise ValueError('缺少本批次构建日志')
    observed = {}
    with log.open(errors='replace') as stream:
        for line in stream:
            match = START.search(line)
            if not match:
                continue
            image, key = match.groups()
            if not FULL.fullmatch(key) or observed.setdefault(key, image) != image:
                raise ValueError('容器标识不完整或镜像冲突')
    return observed


def inspect_chunk(ids, env):
    # 全 ID 查询也可能因本机 Docker 失联而失败，只有逐项明确返回不存在才能判定已回收。
    result = subprocess.run(['docker', 'container', 'inspect', '--format', FORMAT, *ids],
                            text=True, capture_output=True, env=env, timeout=20)
    states = {}
    for line in result.stderr.splitlines():
        if not line.strip():
            continue
        match = re.fullmatch(r'(?:Error response from daemon: |Error: )?No such (?:container|object): ([a-f0-9]{64})', line)
        if not match or match[1] not in ids or match[1] in states:
            raise ValueError('Docker 无法确认每个容器的回收状态')
        states[match[1]] = 'absent'
    if result.returncode not in (0, 1) or bool(result.returncode) != bool(states):
        raise ValueError('Docker 返回码与缺失记录不一致')
    for line in result.stdout.splitlines():
        if not line.strip():
            continue
        parts = line.split(maxsplit=3)
        if len(parts) != 4:
            raise ValueError('容器状态不完整')
        key, status, image, session = parts
        if key not in ids or key in states or ids[key] != image:
            raise ValueError('容器归属或镜像不符')
        states[key] = status if session and session != '<no value>' else 'unverified'
        if states[key] not in {'created','running','restarting','removing','paused','exited','dead','unverified'}:
            raise ValueError('未知容器状态')
    if states.keys() != ids.keys():
        raise ValueError('Docker 遗漏容器状态')
    return states


def observe(log, docker, local, env, wait=0):
    tracked = inventory(log)
    if not tracked:
        return {}
    if not docker or local() != docker:
        raise ValueError('Docker 与执行时不同，禁止按旧 ID 操作')
    deadline = time.monotonic()+wait
    states = {}
    pending = tracked
    while pending:
        keys = sorted(pending)
        for first in range(0, len(keys), 64):
            chunk = {k: tracked[k] for k in keys[first:first+64]}
            states.update(inspect_chunk(chunk, env))
        pending = {k: tracked[k] for k, state in states.items() if state != 'absent'}
        if not pending or time.monotonic() >= deadline:
            break
        time.sleep(2)
    if local() != docker:
        raise ValueError('检查期间 Docker 身份变化')
    return states


def snapshot(env):
    """只读记录 Testcontainers 资源，启动日志缺失时也能发现新增的未回收资源。"""
    inventory = {}
    for kind, flags in (('container', ['-a', '--no-trunc']), ('network', ['--no-trunc']), ('volume', [])):
        ids = subprocess.check_output(
            ['docker', kind, 'ls', '-q', *flags, '--filter', 'label=org.testcontainers'],
            env=env, timeout=20, text=True).splitlines()
        inventory[kind] = sorted(ids)
    return inventory


def remaining(before, after):
    # 其他进程可能同时使用 Docker。未知增量只能阻止封存，不能作为删除依据。
    return {k: sorted(set(after[k]) - set(before[k])) for k in ('container', 'volume', 'network')}


def process_identity(pid):
    """不归档命令行原文。PID 复用时即使命令相同也要核对启动时间。"""
    import hashlib
    proc = subprocess.run(['ps', '-ww', '-p', str(pid), '-o', 'lstart=', '-o', 'command='],
                          text=True, capture_output=True, timeout=5, env={'LC_ALL': 'C'})
    if proc.returncode == 1 and not proc.stdout and not proc.stderr:
        return None
    proc.check_returncode()
    fields = proc.stdout.split(maxsplit=5)
    if len(fields) != 6:
        raise ValueError('无法核验进程')
    return dict(pid=pid, started=' '.join(fields[:5]),
                commandSha256=hashlib.sha256(fields[5].encode()).hexdigest())


# W0 专项驱动的受限快照契约。每个别名分别提交启动回执和独立只读探针结果。
IDENTITY = {
    'postgres': ('systemId', 'database', 'schema'),
    'redis': ('instance', 'prefix'),
    'kafka': ('clusterId', 'topic', 'topicId', 'partitions'),
    'flink': ('jobId', 'checkpoint'),
    'process': ('pid', 'started', 'commandSha256', 'port'),
    'container': ('docker', 'id', 'imageDigest', 'label', 'network', 'volumes'),
    'network': ('docker', 'id', 'label'),
    'volume': ('docker', 'id', 'label'),
}


def reconcile(plan, created, observed, *, closing=False):
    """资源以类型和别名登记。关闭时必须有逐项缺失证明，不能把探针失败当回收。"""
    scope = plan['scope']
    expected = {}
    identities = set()
    for row in created:
        kind = row['kind']
        name = row['name']
        if (kind not in IDENTITY or not name or name in expected or row['scope'] != scope
                or set(row) != {'kind', 'name', 'scope', *IDENTITY[kind]}):
            raise ValueError('资源清单不符')
        for key in IDENTITY[kind]:
            value = row[key]
            if key == 'volumes':
                if not isinstance(value, list) or len(set(value)) != len(value):
                    raise ValueError('卷清单不符')
            elif key in ('partitions', 'pid', 'port'):
                if type(value) is not int or value <= 0 or (key == 'port' and value > 65535):
                    raise ValueError('分区、进程或端口无效')
            elif not isinstance(value, str) or not value.strip():
                raise ValueError('资源指纹缺失')
        if kind == 'container' and not FULL.fullmatch(row['id']):
            raise ValueError('容器需要完整 ID')
        if 'label' in row and row['label'] != scope:
            raise ValueError('归属标签不符')
        if kind == 'redis' and not row['prefix'].startswith(scope + ':'):
            raise ValueError('Redis 前缀越界')
        identity = (kind, row[IDENTITY[kind][0]] if 'docker' not in row else row['id'],
                    row.get('database'), row.get('topicId'))
        if identity in identities:
            raise ValueError('资源重复')
        identities.add(identity)
        expected[name] = row
    if not expected or len(observed) != len(expected):
        raise ValueError('资源缺报')
    for row in created:
        if row['kind'] == 'container':
            for kind, key in [('network', row['network']), *(('volume', v) for v in row['volumes'])]:
                if not any(r['kind'] == kind and r['id'] == key and r['docker'] == row['docker'] for r in created):
                    raise ValueError('遗漏网络或卷')
    for row in observed:
        name = row['name']
        reference = expected.pop(name, None)
        if not reference or row != (dict(reference, status='absent') if closing else reference):
            raise ValueError('资源归属、进程、库或回收状态不符')
