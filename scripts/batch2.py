"""第二批隔离回归。只接受内置套件，专项实链与组件回归分别计数。"""
import argparse
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import signal
import subprocess
import sys
import tempfile
import time
import uuid
import xml.etree.ElementTree as ET

import batch2_resources

PROJECT = Path(__file__).resolve().parents[1]
SUITES = json.loads(Path(__file__).with_name('batch2_suites.json').read_text())
LAB = PROJECT / 'docs/plans/recsys-upgrade/batch-2/LAB.md'

def cases_at(revision=None):
    source = LAB.read_text() if revision is None else command(
        'git', 'show', revision + ':' + str(LAB.relative_to(PROJECT)))
    rows = [(n, re.findall(r'`([a-z-]+)`', col)) for n, col in re.findall(
        r'^\|\[(\d\d)\]\([^|]+\)\|([^|]+)\|', source, re.M)]
    if len(dict(rows)) != 21 or len(rows) != 21 or sum(len(set(c)) for _, c in rows) != 74 or any(
            not c or len(set(c)) != len(c) for _, c in rows):
        raise ValueError('场景目录不完整或重复')
    return dict(rows)


CASES = cases_at()
ENV = {k: os.environ[k] for k in ('HOME', 'PATH', 'JAVA_HOME', 'LANG', 'TMPDIR', 'USER') if k in os.environ}
ENV.update(JAVA_TOOL_OPTIONS='-XX:ActiveProcessorCount=2', PYTHONDONTWRITEBYTECODE='1',
           NACOS_ADDR='127.0.0.1:1', NACOS_DISCOVERY='false', SPRING_CLOUD_NACOS_CONFIG_ENABLED='false')


def require(ok, message):
    if not ok:
        raise ValueError(message)


def command(*args):
    return subprocess.check_output(args, cwd=PROJECT, text=True, env=ENV, timeout=30).strip()


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def write(path, data):
    # 同目录发布，禁止重试覆盖第一次执行的结果。
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as f:
        f.write((json.dumps(data, sort_keys=True, ensure_ascii=False) + '\n').encode())
        f.flush()
        os.fsync(f.fileno())
    try:
        os.link(f.name, path)
    finally:
        Path(f.name).unlink()


def read(path):
    require(not path.is_symlink() and path.is_file() and path.stat().st_size <= 4000000, '证据文件异常')
    return json.loads(path.read_text())


MIND_SHA = '7f6ce7345ce8460ac27f771e4f71c2f13f10653314de112a20519c58247c817f'


def mind_input():
    default = PROJECT / 'recsys-recall/src/main/resources/model/mind_user.onnx'
    model = Path(os.environ.get('BATCH2_MIND', default)).absolute()
    require(model.is_file() and not model.is_symlink() and model.stat().st_size <= 64 << 20
            and digest(model) == MIND_SHA, '04 缺少已冻结的 MIND 模型，请检查 BATCH2_MIND')
    return model


def dfm_input(pin):
    folder = Path(os.environ.get('BATCH2_DFM', ''))
    require(folder.is_absolute() and folder.resolve() == folder and folder.is_dir(), '11 需要独占 BATCH2_DFM 目录')
    path = folder / 'manifest.json'
    bundle = read(path)
    require(bundle['mode'] == 'SYNTHETIC' and digest(path) == pin, '11 仅允许已冻结的合成 DFM')
    require(set(bundle['files']) == {'dfm_cvr_category_vocab.json', 'dfm_cvr_schema.json',
                                    'model_dfm_cvr.onnx'}, 'DFM 清单不完整')
    for name, expected in bundle['files'].items():
        file = folder / name
        require(file.is_file() and not file.is_symlink() and file.stat().st_size < 64 << 20
                and digest(file) == expected, 'DFM 组件不匹配')
    return folder


def expected_methods(source):
    # 参数化用例的每个输入都是必测项。只接受仓库现有的字符串常量列表。
    methods = re.findall(r'@Test\b[^{};]*?void\s+(\w+)\s*\(', source)
    require(len(methods) == len(re.findall(r'@Test\b', source)), '核实普通测试方法')
    multiple = re.findall(r'@ParameterizedTest\s+@ValueSource\(\s*strings\s*=\s*'
                          r'(\{.*?\})\s*\)\s+void\s+(\w+)\s*\(String\s+\w+\)', source, re.S)
    require(len(multiple) == source.count('@ParameterizedTest'), '不支持的参数化来源')
    for literal, name in multiple:
        values = json.loads('[' + literal[1:-1] + ']')
        require(values and all(isinstance(v, str) for v in values), '参数列表异常')
        methods.extend(f'{name}[{i}]' for i in range(1, len(values)+1))
    require(methods and len(methods) == len(set(methods)), '测试方法缺失或重名')
    return sorted(methods)


def manifest(items, run_id, revision, dfm_pin=None, *, archived=False):
    catalog = SUITES
    if archived:
        # 测试目录也按运行提交读取，防止新增套件后旧报告被错误判为缺项。
        require(re.fullmatch(r'[0-9a-f]{40}', revision), '提交号无效')
        catalog = json.loads(command('git', 'show', revision + ':scripts/batch2_suites.json'))
    cases = cases_at(revision) if archived else CASES
    require(set(cases) == set(catalog), '场景目录不完整')
    require(items and items == sorted(set(items)) and set(items) <= set(catalog), '编号不合法')
    require(str(uuid.UUID(run_id)) == run_id, '运行号不合法')
    inputs = {}
    if '04' in items:
        inputs['mind'] = MIND_SHA
    if '11' in items:
        require(re.fullmatch('[a-f0-9]{64}', dfm_pin or ''), '提供 BATCH2_DFM_PIN 锁定合成训练清单')
        inputs['dfm'] = dfm_pin
    required = set(s for n in items for s in catalog[n])
    suites = {}
    if archived:
        # 旧回执按原提交核验。当前分支后续增删用例不应篡改已冻结分母。
        files = command('git', 'ls-tree', '-r', '--name-only', revision).splitlines()
    else:
        files = command('git', 'ls-files', '*/src/test/java/*.java').splitlines()
    for file in files:
        if '/src/test/java/' not in file or not file.endswith('.java'):
            continue
        path = PROJECT / file
        if path.stem not in required:
            continue
        require(path.stem not in suites, '测试类重名')
        module, name = file[:-5].split('/src/test/java/')
        suites[path.stem] = dict(module=module, name=name.replace('/', '.'),
                                 methods=expected_methods(command('git', 'show', revision + ':' + file)
                                                          if archived else path.read_text()))
    require(set(suites) == required, '缺少测试源码')
    return dict(schema=1, runId=run_id, revision=revision, items=items, suites=suites,
                profile='component', inputs=inputs,
                scenarios={n: cases[n] for n in items}, scope='b2-' + run_id)


def local_docker(required=True):
    for key in ('DOCKER_HOST', 'DOCKER_CONTEXT', 'TESTCONTAINERS_HOST_OVERRIDE',
                'TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE'):
        require(not os.getenv(key), '拒绝 Docker 覆盖 ' + key)
    # 冷启与热门榜受控单测没有容器依赖，仍保留对环境覆盖的拒绝检查。
    docker = None
    if required:
        host = command('docker', 'context', 'inspect', '--format', '{{.Endpoints.docker.Host}}')
        require(host.startswith('unix:///') and Path(host[7:]).is_socket(), '仅允许本机 Docker')
        require(Path(host[7:]).samefile('/var/run/docker.sock'), 'Docker 与测试端点不一致')
        config = Path.home() / '.testcontainers.properties'
        if config.exists():
            for line in config.read_text().splitlines():
                if re.match(r'^\s*docker[.]host\b', line):
                    require(line.partition('=')[2].strip().replace(chr(92), '') == host, '测试端点不一致')
        docker = command('docker', 'info', '--format', '{{.ID}}')
        require(docker, '未获得 Docker 身份')
    return docker


def preflight(plan):
    require(not command('git', 'status', '--porcelain'), '工作树不干净')
    require(plan == manifest(plan['items'], plan['runId'], command('git', 'rev-parse', 'HEAD'),
                             plan.get('inputs', {}).get('dfm')), '计划漂移')
    offline = {'ColdCatalogInitializationTest', 'SharedHotReadTest', 'HotReadFailureTest'}
    docker = local_docker(not set(plan['suites']).issubset(offline))
    if '04' in plan['items']:
        mind_input()
    if '11' in plan['items']:
        dfm_input(plan['inputs']['dfm'])
    java = command('mvn', '-v')
    require('Java version: 21.' in java, '需要 JDK 21')
    cache = os.getenv('BATCH2_MAVEN_REPO')
    if cache:
        path = Path(cache)
        require(path.is_absolute() and path.resolve() == path and path.is_dir(), 'Maven 缓存路径无效')
    return dict(runId=plan['runId'], scope=plan['scope'], docker=docker,
                cache=hashlib.sha256((cache or '').encode()).hexdigest(),
                maven=java.splitlines()[0], python=sys.version.split()[0])


def complete(names, methods):
    # Surefire 对 @TempDir、TestReporter 等注入参数保留类型签名。
    require(isinstance(names, list) and all(isinstance(n, str) for n in names), '方法格式不符')
    actual = [re.sub(r'\([\w., $\[\]]*\)(?=$|\[\d+\]$)', '', n) for n in names]
    return sorted(actual) == sorted(methods)


def report(xml, spec):
    require(xml.tag == 'testsuite' and xml.attrib['name'] == spec['name'], '测试类不符')
    tests = xml.findall('testcase')
    require(len(tests) == int(xml.attrib['tests']) > 0, '测试分母不符')
    require(not any(int(xml.attrib[k]) for k in ('failures', 'errors', 'skipped')), '存在失败或跳过')
    names = []
    for test in tests:
        require(test.attrib['classname'] == spec['name'] and not any(
            test.find(tag) is not None for tag in ('failure', 'error', 'skipped', 'flakyFailure', 'flakyError')),
            '测试结果异常')
        names.append(test.attrib['name'])
    require(complete(names, spec['methods']), '必测方法缺失或重复 ' + spec['name'])
    return sorted(names)


def collect(plan, since, root=None, *, bound=False):
    results = {}
    for key, spec in plan['suites'].items():
        paths = list(PROJECT.glob('recsys-*/target/surefire-reports/TEST-*.' + key + '.xml'))
        fresh = [p for p in paths if p.stat().st_mtime_ns >= since]
        require(len(fresh) == 1, '报告缺失、重名或过期 ' + key)
        path = fresh[0]
        require(path.resolve() == PROJECT / spec['module'] / 'target/surefire-reports' /
                ('TEST-' + spec['name'] + '.xml'), '报告路径错误')
        xml = ET.parse(path).getroot()
        if bound:
            tags = [v.get('value') for v in xml.findall("properties/property[@name='batch2.runId']")]
            require(tags == [plan['runId']], 'XML 批次不符')
        results[key] = report(xml, spec)
        if root is not None:
            # 留存可重新判读的测试结果，排除系统属性、日志及调用参数中的敏感信息。
            clean = ET.Element('testsuite', {k: xml.attrib[k] for k in
                                             ('name', 'tests', 'failures', 'errors', 'skipped')})
            if bound:
                clean.set('runId', plan['runId'])
            for case in xml.findall('testcase'):
                ET.SubElement(clean, 'testcase', {k: case.attrib[k] for k in ('name', 'classname')})
            with (root / (key + '.xml')).open('xb') as out:
                ET.ElementTree(clean).write(out, encoding='utf-8')
    return results


def started_process(proc):
    # macOS Python 启动器和 mvn 脚本会 exec 到实际进程。同一 PID 的早期命令不稳定。
    # 只在刚启动且仍由本进程持有的子进程上短暂复读。事后检查绝不更新原记录。
    identity = batch2_resources.process_identity(proc.pid)
    for _ in range(10):
        if proc.poll() is not None:
            break
        time.sleep(0.025)
        if proc.poll() is not None:
            break
        current = batch2_resources.process_identity(proc.pid)
        if current:
            require(not identity or identity['started'] == current['started'], '启动期间 PID 被复用')
            identity = current
    return identity


def launch(args, log, seconds):
    with log.open('xb') as out:
        proc = subprocess.Popen(args, cwd=PROJECT, env=ENV, stdout=out, stderr=out, start_new_session=True)
        try:
            identity = started_process(proc)
            if identity:
                write(log.with_suffix('.process.json'), identity)
            return proc.wait(timeout=seconds)
        except BaseException:
            # 只终止自己创建的进程组，保留未完成状态供 inspect 检查。
            if proc.poll() is not None:
                raise
            os.killpg(proc.pid, signal.SIGTERM)
            try:
                proc.wait(timeout=10)
            except subprocess.TimeoutExpired:
                os.killpg(proc.pid, signal.SIGKILL)
                proc.wait()
            raise


def run(root, plan, resources):
    root.mkdir(mode=0o700)
    write(root / 'plan.json', plan)
    write(root / 'resources.json', resources)
    write(root / 'intent.json', dict(runId=plan['runId'], started=time.time_ns(), pid=os.getpid()))
    if resources.get('docker'):
        write(root / 'before.json', batch2_resources.snapshot(ENV))
    if '14' in plan['items']:
        code = launch([sys.executable, '-B', 'scripts/test_local_authz.py', '-v'], root / 'auth.log', 60)
        if code:
            return 1
    modules = sorted(set(s['module'] for s in plan['suites'].values()))
    flags = ['-Dbatch2.runId=' + plan['runId']]
    if os.getenv('BATCH2_MAVEN_REPO'):
        flags.append('-Dmaven.repo.local=' + os.environ['BATCH2_MAVEN_REPO'])
    if '04' in plan['items']:
        flags.append('-Dbatch2.mind=' + str(mind_input()))
    if '11' in plan['items']:
        flags.append('-Ddfm.test.bundle=' + str(dfm_input(plan['inputs']['dfm'])))
    since = time.time_ns()
    code = launch(['mvn', '-o', '-B', '-fae', '-am', '-pl', ','.join(modules),
                   '-Dsurefire.failIfNoSpecifiedTests=false', '-Dtest=' + ','.join(sorted(plan['suites'])), *flags,
                   'test'], root / 'build.log', 3600)
    write(root / 'exit.json', dict(runId=plan['runId'], code=code))
    if code:
        return 1
    try:
        methods = collect(plan, since, root, bound=True)
    except ValueError as error:
        write(root / 'blocked.json', dict(runId=plan['runId'], reason=str(error)))
        raise
    require(preflight(plan) == resources, '执行期间环境改变')
    write(root / 'methods.json', dict(runId=plan['runId'], scope=plan['scope'], methods=methods))
    write(root / 'summary.json', summary(root, plan, CASES, bound=True))
    return 0


def summary(root, plan, cases=None, *, bound=False):
    require(read(root / 'plan.json') == plan, '批次不符')
    for key in ('resources', 'intent', 'methods', 'exit'):
        row = read(root / (key + '.json'))
        require(row['runId'] == plan['runId'], '跨批次证据')
    require(type(read(root / 'exit.json')['code']) is int and read(root / 'exit.json')['code'] == 0, '构建失败')
    record = read(root / 'methods.json')
    methods = record['methods']
    require(record['scope'] == plan['scope'] == read(root / 'resources.json')['scope'], '范围漂移')
    require(set(methods) == set(plan['suites']), '套件缺失')
    for key, spec in plan['suites'].items():
        result = root / (key + '.xml')
        require(result.is_file() and not result.is_symlink(), '缺少测试报告')
        xml = ET.parse(result).getroot()
        if bound:
            require(xml.get('runId') == plan['runId'], '归档 XML 跨批次')
        require(report(xml, spec) == methods[key], '逐方法报告不一致')
    files = ['plan.json', 'intent.json', 'resources.json', 'methods.json', 'exit.json', 'build.log']
    files.extend(key + '.xml' for key in methods)
    if bound:
        files.append('build.process.json')
        if '14' in plan['items']:
            files.append('auth.process.json')
        if read(root / 'resources.json')['docker']:
            files.append('before.json')
        if 'PreferencePostgresTest' in methods:
            require(any('postgres:' in image for image in batch2_resources.inventory(root / 'build.log').values()),
                    '缺失 PostgreSQL 启动记录')
    if '14' in plan['items']:
        files.append('auth.log')
        auth = (root / 'auth.log').read_text()
        require('Ran 3 tests' in auth and auth.rstrip().endswith('OK'), '权限预检不完整')
    require(all((root / f).is_file() and not (root / f).is_symlink() and (root / f).stat().st_size
                for f in files), '原始证据缺失')
    return dict(runId=plan['runId'], revision=plan['revision'], component='PASS',
                suites=len(methods), tests=sum(map(len, methods.values())),
                evidence={f: digest(root / f) for f in files},
                scenarios={n: dict.fromkeys(c, 'NOT_RUN') for n, c in (cases or CASES).items()})


def scenario_plan(items, case, run_id, revision, *, archived=False):
    """W0 只冻结选择。后续驱动必须另行登记，不能走组件执行分支。"""
    cases = cases_at(revision) if archived else CASES
    checksum = (hashlib.sha256((command('git','show',revision+':'+str(LAB.relative_to(PROJECT)))+'\n').encode()).hexdigest()
                if archived else digest(LAB))
    require(items and items == sorted(set(items)) and set(items) <= set(cases), '专项编号错误')
    require(str(uuid.UUID(run_id)) == run_id, '运行号不合法')
    require(case == 'all' or (len(items) == 1 and case in cases[items[0]]), '专项未登记')
    selected = {n: cases[n] if case == 'all' else [case] for n in items}
    return dict(schema=2, profile='scenario', items=items, selection=case, scenarios=selected,
                runId=run_id, revision=revision, scope='b2-' + run_id, seed=20261230,
                catalogSha256=checksum, limits=dict(seconds=3600, processors=2),
                inputs=[], targets=[], exclusions=[])


def check_attempt(plan, item, case, created, events, result):
    """供驱动接入前的合成自检。这里只验证证据结构，不能签发业务 PASS。"""
    require(plan['profile'] == 'scenario' and case in plan['scenarios'][item], '未冻结的场景')
    binding = {k: plan[k] for k in ('revision', 'scope', 'runId')}
    binding.update(item=item, case=case, attempt=1)
    encoded = json.dumps(plan, sort_keys=True, ensure_ascii=False) + '\n'
    binding['inputSha256'] = hashlib.sha256(encoded.encode()).hexdigest()
    require(all(result.get(k) == v for k, v in binding.items()), '结果与计划不符')
    stages = ['ready', 'observed', 'closed']
    require(len(events) == len(stages), '缺少启动、观察或回收记录')
    timestamp = 0
    for seq, (event, stage) in enumerate(zip(events, stages), 1):
        require(all(event.get(k) == v for k, v in binding.items()), '事件跨批或越界')
        require(event['seq'] == seq and event['stage'] == stage and type(event['atMs']) is int
                and timestamp < event['atMs'], '事件顺序异常')
        timestamp = event['atMs']
        batch2_resources.reconcile(plan, created, event['resources'], closing=stage == 'closed')
    require(events[-1]['atMs'] - events[0]['atMs'] <= plan['limits']['seconds'] * 1000, '超过阶段期限')
    raw = ''.join(json.dumps(row, sort_keys=True, ensure_ascii=False) + '\n' for row in events)
    require(result['eventsSha256'] == hashlib.sha256(raw.encode()).hexdigest(), '事件摘要异常')
    require(result['denominator'] == 1 and result['skipped'] == result['errors'] == 0, '预检缺项')
    return 'NOT_RUN'


def requires_binding(revision):
    # 旧 schema=1 已归档组件没有批次属性。由原提交决定，不能从待验 XML 自行降级。
    return 'batch2.runId' in command('git', 'show', revision + ':scripts/batch2.py')


def lock_path():
    return Path(command('git', 'rev-parse', '--path-format=absolute', '--git-common-dir')) / 'batch2.lock'


def reserve(run_id):
    # 跨树复用同一 UUID 时即便更换证据父目录，也不能重试未知的外部作用。
    directory = lock_path().parent / 'batch2-runs'
    directory.mkdir(exist_ok=True, mode=0o700)
    require(not directory.is_symlink(), '批次登记目录不能是链接')
    write(directory / (run_id + '.json'), dict(runId=run_id, reserved=time.time_ns()))


def outstanding(root, docker, *, wait=0):
    pending = {}
    for name in ('auth', 'build'):
        record = root / (name + '.process.json')
        if record.exists():
            expected = read(record)
            actual = batch2_resources.process_identity(expected['pid'])
            if actual:
                pending[name] = 'running' if actual == expected else 'identity changed'
        elif (root / (name + '.log')).exists():
            pending[name] = 'unknown'
    if docker:
        require(local_docker() == docker, 'Docker 身份变化')
        baseline = read(root / 'before.json')
        deadline = time.monotonic() + wait
        while True:
            delta = batch2_resources.remaining(baseline, batch2_resources.snapshot(ENV))
            if not any(delta.values()) or time.monotonic() >= deadline:
                break
            time.sleep(2)
        require(local_docker() == docker, 'Docker 身份变化')
        pending.update({k: v for k, v in delta.items() if v})
    return pending


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=['init', 'check', 'run', 'verify', 'inspect', 'close'])
    parser.add_argument('--root', type=Path, required=True)
    parser.add_argument('--plan', type=Path)
    parser.add_argument('--item', action='append')
    parser.add_argument('--case', default='component')
    parser.add_argument('--live', action='store_true', help='只读核对已记录的容器 ID')
    parser.add_argument('--retry-of', type=Path, help='只引用前次已封存的专项批次，始终使用新 UUID')
    args = parser.parse_args()
    require(not args.retry_of or (args.action == 'init' and args.case != 'component'), '仅专项初始化可关联前次尝试')
    require(not args.live or args.action=='inspect', '--live 仅用于 inspect')
    root = args.root.absolute()
    require(root.resolve() == root and not root.is_relative_to(PROJECT), '证据目录必须在仓库外且无链接')
    if args.action in ('init', 'check', 'run'):
        require(args.plan is not None, '初始化、检查与执行需要外部计划')
        location = args.plan.absolute()
        require(location.resolve() == location and not location.is_relative_to(PROJECT), '计划须在仓库外且无链接')
        require(root.parent.is_dir() and root.parent.stat().st_uid == os.getuid()
                and not root.parent.stat().st_mode & 0o077, '请在本用户私有目录下创建批次')
    elif args.plan is None:
        args.plan = root / 'plan.json'
    if args.action == 'init':
        require(not root.exists(), '运行目录已存在')
        items = sorted(args.item or SUITES)
        if args.case != 'component':
            import batch2_scenarios as scenarios
            selection = scenario_plan(items, args.case, root.name, command('git', 'rev-parse', 'HEAD'))
            previous = None
            if args.retry_of:
                old = args.retry_of.absolute()
                require(old.resolve() == old and not old.is_relative_to(PROJECT), '引用路径异常')
                prior = read(old/'plan.json')
                previous = read(old/'closed.json')
                require(previous == dict(runId=old.name, summary=digest(old/'summary.json'))
                        and prior['runId'] == old.name and prior['scenarios'] == selection['scenarios']
                        and read(old/'summary.json') == scenarios.summarize(sys.modules[__name__], old, prior),
                        '前批摘要或范围异常')
            write(args.plan, scenarios.frozen(sys.modules[__name__], selection, previous=previous))
            return 0
        write(args.plan, manifest(items, root.name, command('git', 'rev-parse', 'HEAD'),
                                  os.getenv('BATCH2_DFM_PIN')))
        return 0
    plan = read(args.plan)
    require(not args.item or sorted(args.item) == plan['items'], '选择与冻结分母不符')
    if plan.get('profile') == 'scenario' and plan.get('schema') == 3:
        import batch2_scenarios as scenarios
        return scenarios.dispatch(sys.modules[__name__], args, root, plan)
    if plan.get('profile') == 'scenario':
        require(args.action == 'check' and not root.exists(), '专项驱动尚未接入，不允许组件替代')
        require(args.case in ('component', plan['selection']), '选择不符')
        require(not command('git', 'status', '--porcelain') and plan == scenario_plan(
            plan['items'], plan['selection'], root.name, command('git', 'rev-parse', 'HEAD')), '专项计划漂移')
        print('专项目录核对通过，未执行', plan['scenarios'])
        return 0
    require(args.case == 'component', '尚未接入该专项，不允许回退到组件测试')
    if args.action in ('check', 'run'):
        require(root.name == plan['runId'], '目录名须等于运行号')
        require(not root.exists(), '运行目录已存在')
        with open(lock_path(), 'a') as lock:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            resources = preflight(plan)
            if args.action == 'run':
                reserve(plan['runId'])
                return run(root, plan, resources)
        return 0
    require(read(root / 'plan.json') == plan, '运行计划不符')
    require(root.name == plan['runId'], '跨目录复用')
    if args.action == 'inspect':
        print(plan['runId'], sorted(p.name for p in root.iterdir()))
        if args.live:
            resources = read(root / 'resources.json')
            require(resources['runId'] == plan['runId'] and resources['scope'] == plan['scope'], '资源批次不符')
            if 'cache' in resources:
                print('待核对', outstanding(root, resources['docker']))
            if not (root / 'build.log').exists():
                print('构建未启动或缺少日志，禁止封存')
                return 2
            states = batch2_resources.observe(root / 'build.log', resources['docker'], local_docker, ENV)
            print('启动记录', len(states), '未回收', {k:v for k,v in states.items() if v != 'absent'})
        return 0
    require(plan == manifest(plan['items'], plan['runId'], plan['revision'], plan['inputs'].get('dfm'), archived=True),
            '测试分母与原始提交不符')
    bound = requires_binding(plan['revision'])
    expected = summary(root, plan, cases_at(plan['revision']), bound=bound)
    require(read(root / 'summary.json') == expected, '报告不一致')
    sealed = root / 'closed.json'
    seal = dict(runId=plan['runId'], summary=digest(root / 'summary.json'))
    if sealed.exists() or sealed.is_symlink():
        stored = read(sealed)
        if bound:
            require('absent' in stored, '缺少回收记录')
        if 'absent' in stored:
            seal['absent'] = sorted(batch2_resources.inventory(root / 'build.log'))
        require(stored == seal, '封存摘要漂移')
    elif args.action == 'close':
        # 由 Testcontainers 自行回收。只等待已登记的全 ID，禁止按名字推测归属。
        states = batch2_resources.observe(root / 'build.log', read(root / 'resources.json')['docker'],
                                         local_docker, ENV, wait=45)
        require(all(v == 'absent' for v in states.values()), '仍有容器未回收，使用 inspect --live 核对')
        if bound:
            require(not outstanding(root, read(root / 'resources.json')['docker'], wait=15), '存在未回收或未知资源')
        seal['absent'] = sorted(states)
        write(sealed, seal)
    print('组件回归通过', expected['suites'], expected['tests'], '专项场景未执行')
    return 0


if __name__ == '__main__':
    os.umask(0o077)
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(2))
    try:
        sys.exit(main())
    except (OSError, ValueError, KeyError, TypeError, ET.ParseError, subprocess.SubprocessError) as error:
        print('BLOCKED', error, file=sys.stderr)
        sys.exit(2)
