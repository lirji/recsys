"""专项执行与离线核验。仅运行当前提交内显式登记的函数，外部计划没有命令执行权。"""
from collections import Counter
from pathlib import Path
import fcntl
import hashlib
import json
import os
import uuid
import re
import subprocess
import time

import batch2_catalog
import batch2_cvr
import batch2_experiment
import batch2_feedback
import batch2_finance
import batch2_identity
import batch2_images
import batch2_observation
import batch2_personal
import batch2_recall
import batch2_recovery
import batch2_search
import batch2_trade
import batch2_uplift
import batch2_versions
import batch2_windows
import check_isolated_feed_load

identity = batch2_identity

REGISTRY = 'scripts/batch2_drivers.json'
SOURCES = [REGISTRY, 'scripts/batch2_scenarios.py', 'scripts/batch2_identity.py',
           'scripts/test-authorized-flow.py', 'scripts/check_local_authz.py']
# 只从当前代码装配固定适配器，计划中的名称不参与模块加载。
ADAPTERS = {
    'batch2_catalog': batch2_catalog,
    'batch2_cvr': batch2_cvr,
    'batch2_experiment': batch2_experiment,
    'batch2_feedback': batch2_feedback,
    'batch2_finance': batch2_finance,
    'batch2_identity': batch2_identity,
    'batch2_images': batch2_images,
    'batch2_observation': batch2_observation,
    'batch2_personal': batch2_personal,
    'batch2_recall': batch2_recall,
    'batch2_recovery': batch2_recovery,
    'batch2_search': batch2_search,
    'batch2_trade': batch2_trade,
    'batch2_uplift': batch2_uplift,
    'batch2_versions': batch2_versions,
    'batch2_windows': batch2_windows,
    'check_isolated_feed_load': check_isolated_feed_load,
}
# 驱动入口之外实际参与试验的测试宿主也必须可从原提交定位。
ENGINE_TEST = 'recsys-rec-engine/src/test/java/com/recsys/recengine/'
EXTRA_SOURCES = {
    'batch2_identity': ['scripts/Batch2IdentityHost.java', 'scripts/test_batch2_identity.cjs'],
    'batch2_recall': ['scripts/check_local_recall.py', ENGINE_TEST+'RecallCohortIT.java',
                      ENGINE_TEST+'LocalIndexesIT.java'],
    'batch2_search': ['scripts/Batch2SearchHost.java', 'recsys-offline/train/train_search_pairs.py',
                      'scripts/test_batch2_search.cjs', 'console/src/pages/me/SearchSuggest.tsx',
                      'console/src/api/personalSearch.ts', 'console/src/config/features.ts',
                      'console/src/config/personal.ts'],
    'batch2_images': ['scripts/Batch2SearchHost.java', 'scripts/Batch2ImageHost.java',
                      'scripts/prepare_local_posters.py', 'scripts/batch2_search.py'],
    'batch2_uplift': ['scripts/Batch2UpliftHost.java', 'scripts/Batch2TradeHost.java',
                      'scripts/batch2_ad_host.py',
                      'recsys-ad-serving/src/test/java/com/recsys/adserving/grpc/PilotTradeLoopbackPostgresTest.java',
                      'recsys-advertiser/src/test/java/com/recsys/advertiser/pilot/PartnerMutualTlsTest.java'],
    'batch2_trade': ['scripts/Batch2TradeHost.java', 'scripts/batch2_ad_host.py',
                     'scripts/Batch2BillingRecovery.java'],
    'batch2_finance': ['scripts/Batch2FinanceHost.java', 'scripts/batch2_ad_host.py'],
    'batch2_catalog': ['scripts/Batch2CatalogHost.java', 'scripts/batch2_ad_host.py',
                       'scripts/Batch2CatalogRecovery.java'],
    'batch2_personal': ['scripts/Batch2PersonalHost.java', 'scripts/test_batch2_personal.cjs',
                        'scripts/check_rank_rehearsal.py', ENGINE_TEST+'personal/SessionRankingIT.java'],
    'batch2_windows': ['scripts/Batch2WindowsHost.java'] + [
        'recsys-streaming/src/test/java/com/recsys/streaming/reliable/'+name+'.java'
        for name in ('FeatureFixture', 'FeatureWireTest', 'FeatureRecoveryTest')],
    'batch2_feedback': ['scripts/Batch2FeedbackHost.java', ENGINE_TEST+'FeedbackCacheProbe.java',
                        ENGINE_TEST+'CandidateMultiInstanceIT.java', ENGINE_TEST+'filter/seen/SeenRecoveryFixture.java',
                        ENGINE_TEST+'filter/seen/VersionedSeenKafkaRedisTest.java'],
    'batch2_recovery': ['scripts/batch2_snapshot.py'],
    'check_isolated_feed_load': ['scripts/Batch2ColdProbe.java', 'scripts/Batch2Pressure.java',
                                 'scripts/check_batch2_mixed.py', 'scripts/batch2_mixed_background.py',
                                 'scripts/check_rank_rehearsal.py'],
    'batch2_observation': ['scripts/Batch2GrpcClient.java', 'scripts/Batch2GrpcServer.java',
                           'scripts/ops1_window.py', 'scripts/ops1_capture.py',
                           'scripts/ops1_incident.py', 'scripts/check_rank_rehearsal.py'],
    'batch2_cvr': ['recsys-ad-serving/src/test/java/com/recsys/ad/IsolatedCvrHostsIT.java',
                   'scripts/check_cvr_rollout.py', 'scripts/check-cvr-shard.sql',
                   'recsys-offline/train/train_dfm.py',
                   'recsys-offline/src/test/java/com/recsys/offline/CvrSnapshotParityIT.java',
                   'recsys-ad-serving/src/test/java/com/recsys/ad/CvrScoringProcessIT.java'],
    'batch2_versions': ['scripts/check_rank_rehearsal.py', ENGINE_TEST+'experiment/ExperimentWindowIT.java'],
    'batch2_experiment': ['recsys-offline/src/test/java/com/recsys/offline/ExperimentLineageIT.java'],
}
SAMPLE_PIN = '18f36df0fe0644a4fe31b5bce3c80a0a5a826607081e2e778dd4ffb765f6bec5'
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
    # 旧身份准备计划沿用当时的输入列表。新增场景的程序和隔离数据都须绑定。
    names = sorted({spec['driver'] for entries in manifest.values() for spec in entries.values()}
                   - {'identity-v1'})
    for name in names:
        require(name in ADAPTERS, '未登记的适配器')
        filename = 'scripts/' + name + '.py'
        for path in [filename, *EXTRA_SOURCES.get(name, [])]:
            source[path] = contents(path)
        module = ADAPTERS[name]
        if not archived:
            expected = {i + '/' + c: spec for i, entries in manifest.items()
                        for c, spec in entries.items() if spec['driver'] == name}
            require(expected == {key: dict(spec, driver=name) for key, spec in module.SCENARIOS.items()},
                    '实现和登记场景不一致')
    jobs = {}
    for item, names in selected.items():
        require(item in catalog and names and set(names) <= set(catalog[item]), '场景选择无效')
        for name in names:
            jobs[item+'/'+name] = manifest.get(item, {}).get(name)
    if any(x and x['driver'] in ADAPTERS for x in jobs.values()):
        selection = dict(selection, sample=dict(usage='SYNTHETIC_ONLY', sha256=SAMPLE_PIN))
    if previous is not None:
        require(set(previous) == {'runId', 'summary'} and previous['runId'] != selection['runId']
                and str(uuid.UUID(previous['runId'])) == previous['runId']
                and re.fullmatch('[0-9a-f]{64}', previous['summary']), '重试引用无效')
    return dict(selection, schema=3, jobs=jobs, previous=previous, inputs=[
        dict(file=p, sha256=hashlib.sha256(body.encode()).hexdigest()) for p, body in source.items()])


def private_input(variable):
    directory = Path(os.getenv(variable, ''))
    require(directory.is_absolute() and directory.resolve() == directory and directory.is_dir()
            and directory.stat().st_uid == os.getuid(), '需要专用本地目录 ' + variable)
    return directory


def bind_personal_source(b, data, resources):
    # 来源只能由总控显式选定，不能自动挑选最近一次成功记录。
    path = data/'isolated'/'experiment-input.json'
    if not path.exists() and not path.is_symlink():
        return
    require(path.resolve() == path, '本人来源路径越界')
    pin = b.read(path)
    require(isinstance(pin, dict) and set(pin) == {'runId', 'summary'}
            and all(isinstance(value, str) for value in pin.values()), '本人来源字段异常')
    resources['personalSource'] = pin
    batch2_experiment.approved_source(resources)


def preflight(b, plan):
    if 'sample' in plan:
        try:
            data = private_input('BATCH2_DATA_ROOT')
            cache = private_input('BATCH2_MAVEN_REPO')
            require(not cache.is_relative_to(data) and not data.is_relative_to(cache), '样本和缓存重叠')
            require(b.digest(data/'labs/manifest.json') == plan['sample']['sha256'], '未冻结的样本')
            b.command('python3','-B','test-data/parallel-labs/pack.py',str(data))
            require(not os.environ.get('DOCKER_CONFIG'), '拒绝环境覆盖')
            resources = dict(runId=plan['runId'], scope=plan['scope'], revision=plan['revision'],
                             data=str(data), m2=str(cache), sample=plan['sample'], docker=b.local_docker())
            if '12' in plan['items']:
                bind_personal_source(b, data, resources)
            if '04' in plan['items']:
                interpreter = Path(os.environ.get('BATCH2_RANK_PYTHON', ''))
                require(interpreter.is_absolute() and interpreter.is_file() and os.access(interpreter,os.X_OK),
                        '缺少召回参考解释器')
                resources['rankPython'] = str(interpreter)
            if set(plan['items']) & {'08', '15', '19', '20', '35'}:
                resources.update(release=str(data/'release'), bge=str(data/'bge'),
                                 pin='cd5c37cb0d73c783517b47f9ca5d7cf3b8767a7e8b6e3bb39cbc578f7c12bc6a')
            if set(plan['items']) & {'14', '15', '35'}:
                resources.update(identity.inputs(b.command))
            return resources
        except (OSError, ValueError, subprocess.SubprocessError):
            return dict(blocked='SCENARIO_INPUTS_MISSING')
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
    if 'sample' in resources:
        binding = rows[0]['binding']
        key = binding['item']+'/'+binding['case']
        module = next((m for m in ADAPTERS.values() if key in m.SCENARIOS), None)
        require(resources['docker'] == b.local_docker(), 'Docker 身份漂移')
        if module is None:
            return []
        pending = module.remaining_case(resources, rows) if hasattr(module, 'remaining_case') else []
        require(isinstance(pending, list) and resources['docker'] == b.local_docker(), '资源复核失败')
        return pending
    owners = [r['data']['owner'] for r in rows if r['stage'] == 'intent']
    volumes = [v for r in rows if r['stage'] == 'issuer' for v in r['data']['volumes']]
    if not owners:
        return []
    require(resources['docker'] == b.local_docker(), 'Docker 身份漂移')
    pending = identity.remaining(b.command, owners, volumes)
    require(resources['docker'] == b.local_docker(), '资源复核期间 Docker 身份变化')
    return pending


def prerequisite(spec, resources, statuses):
    if not spec or (spec['driver'] not in DRIVERS and spec['driver'] not in ADAPTERS):
        return 'NO_DRIVER'
    for key in spec['requires']:
        result = statuses.get(key, {})
        # 08 内部在功能硬断言成功后可继续采样，未批准的容量阈值仍不计通过。
        if (spec['driver'] == 'check_isolated_feed_load' and key.startswith('08/')
                and result.get('status') == 'MEASURED' and result.get('reason') == 'FUNCTIONAL_CHECKS_PASS'):
            continue
        if result.get('status') != 'PASS':
            return 'MISSING_DEPENDENCY'
    return resources.get('blocked')


# 新驱动由运行器负责人同时登记执行函数和离线复算函数。计划不得指定模块或解释器。
DRIVERS = {'identity-v1': identity.provision}
VERIFIERS = {}


def observed(spec, rows, directory=None):
    """业务适配器复算原始事件。故障类须同时证明生效、停用及同目标恢复。"""
    module = ADAPTERS.get(spec['driver'])
    validator = module.verify_case if module else VERIFIERS.get(spec['driver'])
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
    # 训练包、快照独立存储。目录只能由运行号、编号和尝试号定位，事件不得指定外部路径。
    if spec['driver'] == 'batch2_cvr':
        require(directory is not None, '缺少训练证据目录')
        status, reason = validator(spec, rows, directory)
    else:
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
    if names[-2] == 'failed':
        require(not required and spec['driver'] in ADAPTERS, '缺少执行前置')
        return dict(bound, status='FAIL', reason='DRIVER_ERROR', eventsSha256=b.digest(log), exitCode=1)
    if names[-2] != 'blocked':
        require(not required, '未满足前置')
        if spec['driver'] == 'batch2_experiment':
            require(rows[1]['data'].get('personalSource') == resources.get('personalSource'), '本人来源漂移')
        status, reason = observed(spec, rows[1:-1], directory)
        return dict(bound, status=status, reason=reason, eventsSha256=b.digest(log),
                    exitCode={'PASS':0, 'FAIL':1, 'MEASURED':3}[status])
    reason = rows[-2]['data']['reason']
    if required:
        require(reason == required and len(rows) == 3, '前置不符')
    elif spec['driver'] in ADAPTERS:
        require(len(rows) == 3 and re.fullmatch('[A-Z][A-Z0-9_]{1,95}', reason), '只能在执行前声明条件缺失')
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


def failure_location(exc):
    # 只保留代码位置。异常文本、命令行和局部变量可能包含身份材料。
    frame = exc.__traceback__
    locations = []
    while frame:
        code = frame.tb_frame.f_code
        file = Path(code.co_filename)
        if file.parent == Path(__file__).parent and re.fullmatch(r'[a-z0-9_]+[.]py', file.name):
            locations.append(dict(file=file.name, function=code.co_name, line=frame.tb_lineno))
        frame = frame.tb_next
    evidence = dict(error=type(exc).__name__, locations=locations[-8:])
    # 浏览器仅允许登记固定阶段和标准错误名，排除请求、凭据及个人标识。
    if isinstance(exc, ValueError) and re.fullmatch(
            r'browser (begin|discovery|callback|click|credentials|delivery|preferences|visible)'
            r'(-[1-5][0-9]{2})?-(AssertionError|TimeoutError|TypeError|Error)', str(exc)):
        evidence['browserStage'] = str(exc).split(' ')[1]
    return evidence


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
                require(resources == preflight(b, plan), '执行前输入漂移')
                module = ADAPTERS.get(spec['driver'])
                try:
                    if module:
                        module.run_case(key, directory, dict(resources), emit)
                        require(resources == preflight(b, plan), '执行后输入漂移')
                    else:
                        DRIVERS[spec['driver']](b.command, resources, emit)
                except (OSError, ValueError, RuntimeError, AssertionError, subprocess.SubprocessError) as exc:
                    if module:
                        emit('failed', failure_location(exc))
                    else:
                        emit('blocked', dict(reason='PROVISION_FAILED'))
            pending = live(b, resources, events(log, bound))
            require(not pending, '存在未回收资源，请 inspect --live')
            emit('closed', dict(pending=pending))
        result = derive(b, directory, plan, key, bound, resources, statuses)
        b.write(directory/'result.json', result)
        statuses[key] = result
    b.write(root/'summary.json', summarize(b, root, plan))


def summarize(b, root, plan):
    resources = b.read(root/'resources.json')
    if 'sample' in plan and 'blocked' not in resources:
        require(all(resources[k] == plan[k] for k in ('scope','revision','runId','sample')), '输入身份漂移')
    catalog = b.cases_at(plan['revision'])
    status = {i+'/'+c: 'NOT_RUN' for i, cases in catalog.items() for c in cases}
    attempts = {}
    verified = {}
    for key in ordered(plan):
        directory = path_for(root, key)
        result = derive(b, directory, plan, key, binding(b, root, plan, key), resources, verified)
        require(b.read(directory/'result.json') == result, '结果与原始事件不一致')
        verified[key] = result
        status[key] = result['status']
        attempts[key] = dict(reason=result['reason'], sha256=b.digest(directory/'result.json'))
    totals = Counter(status.values())
    require(len(status) == sum(totals.values()) == 74, '专项分母漂移')
    return dict(runId=plan['runId'], revision=plan['revision'], scenarios=status, attempts=attempts,
                totals={s: totals[s] for s in STATES}, previous=plan['previous'])


def dispatch(b, args, root, plan):
    require(plan['runId'] == root.name and args.case in ('component', plan['selection'])
            and (not args.item or sorted(args.item) == plan['items']), '选择或目录错误')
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
