"""专项执行与离线核验。仅运行当前提交内显式登记的函数，外部计划没有命令执行权。"""
from collections import Counter
import fcntl
import hashlib
import json
import os
import uuid
import re
import subprocess
import time

import batch2_identity as identity

REGISTRY = 'scripts/batch2_drivers.json'
SOURCES = [REGISTRY, 'scripts/batch2_scenarios.py', 'scripts/batch2_identity.py',
           'scripts/test-authorized-flow.py', 'scripts/check_local_authz.py']
STATES = ('PASS', 'FAIL', 'BLOCKED', 'NOT_RUN', 'MEASURED')


def require(ok, message):
    if not ok:
        raise ValueError(message)


def frozen(b, selection, *, archived=False, previous=None):
    revision = selection['revision']
    require(re.fullmatch('[a-f0-9]{40}', revision), '提交无效')
    def contents(name):
        if archived:
            return b.command('git', 'show', revision + ':' + name)
        return (b.PROJECT / name).read_text().strip()
    source = {p: contents(p) for p in SOURCES}
    manifest = json.loads(source[REGISTRY])
    catalog = b.cases_at(revision) if archived else b.CASES
    selected = selection['scenarios']
    for item, entries in manifest.items():
        require(item in catalog and entries.keys() <= set(catalog[item]), '驱动目录异常')
    jobs = {}
    for item, names in selected.items():
        require(item in catalog and names and set(names) <= set(catalog[item]), '场景选择无效')
        for name in names:
            jobs[item+'/'+name] = manifest.get(item, {}).get(name)
    if previous is not None:
        require(set(previous) == {'runId', 'summary'} and previous['runId'] != selection['runId']
                and str(uuid.UUID(previous['runId'])) == previous['runId']
                and re.fullmatch('[0-9a-f]{64}', previous['summary']), '重试引用无效')
    return dict(selection, schema=3, jobs=jobs, previous=previous, inputs=[
        dict(file=p, sha256=hashlib.sha256(body.encode()).hexdigest()) for p, body in source.items()])


def preflight(b, plan):
    if not any(spec and spec['driver'] == 'identity-v1' for spec in plan['jobs'].values()):
        return dict(blocked='NO_DRIVER')
    try:
        require(not os.environ.get('DOCKER_CONFIG'), '禁止 Docker 配置覆盖')
        docker = b.local_docker()
        return dict(docker=docker, **identity.inputs(b.command))
    except (OSError, ValueError, subprocess.SubprocessError):
        return dict(blocked='IDENTITY_INPUTS_MISSING')


def path_for(root, key):
    item, case = key.split('/')
    require(re.fullmatch('[0-9]{2}', item) and re.fullmatch('[a-z-]+', case), '路径异常')
    directory = root / item / case / '1'
    require(directory.resolve() == directory, '拒绝目录链接')
    return directory


def binding(b, root, plan, key):
    item, case = key.split('/')
    return dict(runId=plan['runId'], scope=plan['scope'], revision=plan['revision'], item=item,
                case=case, attempt=1, inputSha256=b.digest(root/'plan.json'),
                resourceSha256=b.digest(root/'resources.json'))


def events(path, expected):
    require(path.is_file() and not path.is_symlink() and 0 < path.stat().st_size <= 4_000_000, '事件文件缺失或过大')
    raw = path.read_bytes()
    require(raw.endswith(b'\n'), '事件文件中断')
    rows = []
    for idx, line in enumerate(raw.splitlines(), 1):
        row = json.loads(line)
        require(row['seq'] == idx and row['binding'] == expected and type(row['atMs']) is int
                and type(row['elapsedNs']) is int and row['elapsedNs'] >= 0
                and (not rows or row['elapsedNs'] >= rows[-1]['elapsedNs']), '事件序号、批次或时间不符')
        rows.append(row)
    return rows


def live(b, resources, rows):
    owners = [r['data']['owner'] for r in rows if r['stage'] == 'intent']
    volumes = [v for r in rows if r['stage'] == 'issuer' for v in r['data']['volumes']]
    if not owners:
        return []
    require(resources['docker'] == b.local_docker(), 'Docker 身份漂移')
    pending = identity.remaining(b.command, owners, volumes)
    require(resources['docker'] == b.local_docker(), '资源复核期间 Docker 身份变化')
    return pending


def prerequisite(spec, resources, statuses):
    if not spec or spec['driver'] not in DRIVERS:
        return 'NO_DRIVER'
    if any(statuses.get(k) != 'PASS' for k in spec['requires']):
        return 'MISSING_DEPENDENCY'
    return resources.get('blocked')


# 新驱动由运行器负责人同时登记执行函数和离线复算函数。计划不得指定模块或解释器。
DRIVERS = {'identity-v1': identity.provision}
VERIFIERS = {}


def observed(spec, rows):
    """业务适配器复算原始事件。故障类须同时证明生效、停用及同目标恢复。"""
    validator = VERIFIERS.get(spec['driver'])
    require(validator is not None, '无业务复核器')
    phases = ['ready', 'observed']
    if spec['fault']:
        phases = ['ready', 'fault', 'observed', 'disabled', 'recovered']
    require([r['stage'] for r in rows] == phases, '缺观察、故障或恢复阶段')
    if spec['fault']:
        target = rows[0]['data']['target']
        require(target and all(r['data']['target'] == target for r in rows)
                and rows[1]['data']['fault'] == spec['fault']
                and rows[1]['data']['effective'] is True
                and rows[-2]['data']['effective'] is False
                and rows[-1]['data']['healthy'] is True, '故障未触发、未关闭或恢复目标不符')
    status, reason = validator(spec, rows)
    require(status in ('PASS','FAIL','MEASURED') and reason, '业务复算结果无效')
    return status, reason


def derive(b, directory, plan, key, bound, resources, statuses):
    log = directory / 'events.jsonl'
    rows = events(log, bound)
    names = [row['stage'] for row in rows]
    require(names[0] == 'begin' and names[-1] == 'closed' and len(names) >= 3
            and rows[-1]['data'] == {'pending': []}, '启动、结果或回收证据不完整')
    require(rows[-1]['elapsedNs'] <= plan['limits']['seconds'] * 10**9, '运行超过时限')
    spec = plan['jobs'][key]
    required = prerequisite(spec, resources, statuses)
    if names[-2] != 'blocked':
        require(not required, '未满足前置')
        status, reason = observed(spec, rows[1:-1])
        return dict(bound, status=status, reason=reason, eventsSha256=b.digest(log),
                    exitCode={'PASS':0, 'FAIL':1, 'MEASURED':3}[status])
    reason = rows[-2]['data']['reason']
    if required:
        require(reason == required and len(rows) == 3, '前置不符')
    elif reason == 'ACCESS_MATRIX_REQUIRED':
        require(names[1:-2] == ['intent','issuer','intent','issuer'], '双组织准备证据缺失')
        pair = [rows[2]['data'], rows[4]['data']]
        for idx, record in enumerate(pair):
            require(re.fullmatch('[0-9a-f]{14}', record['owner'])
                    and rows[1+2*idx]['data'] == dict(owner=record['owner'], organization=record['organization'])
                    and record['organization'] == ('orgalpha','orgbeta')[idx]
                    and 0 < record['issuerPort'] <= 65535
                    and all(re.fullmatch('[0-9a-f]{64}', value) for value in
                            [record['network'], *record['containers'].values()])
                    and record['database'] == 'casdoor' and record['systemId'].isdigit()
                    and set(record['containers']) == set(resources['images'][:2])
                    and len(set(record['containers'].values())) == 2, '身份库或容器不符')
        require(all(pair[0][k] != pair[1][k] for k in ('owner','network','client','organization',
                    'scope','systemId','issuerPort')) and
                set(pair[0]['containers'].values()).isdisjoint(pair[1]['containers'].values()), '双组织资源重复')
    else:
        require(reason == 'PROVISION_FAILED' and names[1:-2] == ['intent','issuer','intent','issuer'][:len(rows)-3],
                '驱动故障记录不符')
    # 身份准备只证明输入可用。没有访问矩阵或故障观察，严禁从驱动返回码推导业务通过。
    return dict(bound, status='BLOCKED', reason=reason, eventsSha256=b.digest(log), exitCode=2)


def ordered(plan):
    # json 的对象排序不代表场景依赖顺序，始终按冻结的目录列表调度。
    return [item+'/'+name for item in plan['items'] for name in plan['scenarios'][item]]


def execute(b, root, plan, resources):
    root.mkdir(mode=0o700)
    b.write(root/'plan.json', plan)
    b.write(root/'resources.json', resources)
    statuses = {}
    for key in ordered(plan):
        spec = plan['jobs'][key]
        directory = path_for(root, key)
        directory.mkdir(mode=0o700, parents=True)
        bound = binding(b, root, plan, key)
        log = directory / 'events.jsonl'
        started = time.monotonic_ns()
        with log.open('x') as stream:
            sequence = 0
            def emit(stage, data):
                nonlocal sequence
                sequence += 1
                row = dict(seq=sequence, binding=bound, atMs=time.time_ns()//10**6,
                           elapsedNs=time.monotonic_ns()-started, stage=stage, data=data)
                stream.write(json.dumps(row, sort_keys=True, allow_nan=False)+'\n')
                stream.flush()
                os.fsync(stream.fileno())
            emit('begin', {})
            reason = prerequisite(spec, resources, statuses)
            if reason:
                emit('blocked', dict(reason=reason))
            else:
                try:
                    require(resources == preflight(b, plan), '执行前输入漂移')
                    DRIVERS[spec['driver']](b.command, resources, emit)
                except (OSError, ValueError, RuntimeError, subprocess.SubprocessError):
                    emit('blocked', dict(reason='PROVISION_FAILED'))
            pending = live(b, resources, events(log, bound))
            require(not pending, '存在未回收资源，请 inspect --live')
            emit('closed', dict(pending=pending))
        result = derive(b, directory, plan, key, bound, resources, statuses)
        b.write(directory/'result.json', result)
        statuses[key] = result['status']
    b.write(root/'summary.json', summarize(b, root, plan))


def summarize(b, root, plan):
    resources = b.read(root/'resources.json')
    catalog = b.cases_at(plan['revision'])
    status = {i+'/'+c: 'NOT_RUN' for i, cases in catalog.items() for c in cases}
    attempts = {}
    for key in ordered(plan):
        directory = path_for(root, key)
        result = derive(b, directory, plan, key, binding(b, root, plan, key), resources, status)
        require(b.read(directory/'result.json') == result, '结果与原始事件不一致')
        status[key] = result['status']
        attempts[key] = dict(reason=result['reason'], sha256=b.digest(directory/'result.json'))
    totals = Counter(status.values())
    require(len(status) == sum(totals.values()) == 74, '专项分母漂移')
    return dict(runId=plan['runId'], revision=plan['revision'], scenarios=status, attempts=attempts,
                totals={s: totals[s] for s in STATES}, previous=plan['previous'])


def dispatch(b, args, root, plan):
    require(plan['runId'] == root.name and args.case in ('component', plan['selection']), '选择或目录错误')
    creating = args.action in ('check','run')
    require(re.fullmatch('[a-f0-9]{40}', plan['revision']), '提交无效')
    if creating:
        require(not root.exists() and not b.command('git','status','--porcelain')
                and b.command('git','rev-parse','HEAD') == plan['revision'], '目录复用或工作树漂移')
    else:
        require(b.read(root/'plan.json') == plan, '计划不符')
    original = b.scenario_plan(plan['items'], plan['selection'], root.name, plan['revision'], archived=not creating)
    require(plan == frozen(b, original, archived=not creating, previous=plan['previous']), '专项计划漂移')
    if creating:
        with b.lock_path().open('a') as lock:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            resources = preflight(b, plan)
            if args.action == 'check':
                print('专项输入预检', resources.get('blocked','READY'), list(plan['jobs']))
                return 2 if 'blocked' in resources or not all(plan['jobs'].values()) else 0
            b.reserve(plan['runId'])
            execute(b, root, plan, resources)
    if args.action == 'inspect':
        print(plan['runId'], '已封存' if (root/'closed.json').exists() else '待复核')
        for key in ordered(plan):
            directory = path_for(root, key)
            print(key, '有结果' if (directory/'result.json').exists() else '中断或未运行')
            if args.live and (directory/'events.jsonl').exists():
                print('残留', live(b, b.read(root/'resources.json'),
                                 events(directory/'events.jsonl', binding(b, root, plan, key))))
        return 0
    summary = summarize(b, root, plan)
    require(b.read(root/'summary.json') == summary, '专项摘要漂移')
    sealed = root/'closed.json'
    seal = dict(runId=plan['runId'], summary=b.digest(root/'summary.json'))
    if sealed.exists():
        require(b.read(sealed) == seal, '封存摘要漂移')
    elif args.action == 'close':
        for key in ordered(plan):
            rows = events(path_for(root,key)/'events.jsonl', binding(b,root,plan,key))
            require(not live(b, b.read(root/'resources.json'), rows), '未回收资源')
        b.write(sealed, seal)
    print(summary['totals'], {k:v['reason'] for k,v in summary['attempts'].items()})
    if args.action == 'close':
        return 0
    return next((code for key, code in [('FAIL',1),('BLOCKED',2),('MEASURED',3)] if summary['totals'][key]), 0)
