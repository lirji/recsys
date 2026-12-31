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
