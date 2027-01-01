"""08 独占回环链路与匿名请求账复算。原脚本入口只读离线报告。"""

import argparse
import json
import math
from collections import Counter
from pathlib import Path


def stages(events):
    """仅从同一合成请求的实测计数定位阶段。没有证据时保留未知。"""
    results, channels = Counter(), Counter()
    for row in events:
        path = row.get('path')
        if not isinstance(path, dict) or any(type(v) is not int or v < -1 for v in path.values()):
            raise ValueError('请求阶段记录缺失或无效')
        for key in path:
            if '.' in key:
                channels[key] += 1
        if row['status'] == 'success':
            if any(path.get(k, 0) < 3 for k in ('merged', 'filtered', 'preRanked')):
                raise ValueError('成功页缺少完整召回和排序记录')
            if not any(k.endswith('.results') and n > 0 for k, n in path.items()):
                raise ValueError('成功页缺少实际通道命中')
            continue
        if row['status'] != 'empty':
            results[row['status']] += 1
        elif path.get('merged') == 0:
            results['recall'] += 1
        elif path.get('filtered') == 0:
            results['filter'] += 1
        elif path.get('preRanked') == 0:
            results['preRank'] += 1
        elif path.get('preRanked', 0) > 0:
            results['afterPreRank'] += 1
        else:
            results['unknown'] += 1
    return {'failures': dict(results), 'channels': dict(channels)}


def summarize(events):
    if len(events) != 600 or sorted(row['seq'] for row in events) != list(range(600)):
        raise ValueError('请求账不完整')
    counts, http = Counter(), Counter()
    extended = any('httpCode' in row for row in events)
    latency, success, lateness = [], [], []
    for row in events:
        status = row['status']
        if extended:
            code = row.get('httpCode')
            if type(code) is not int or not (code == 0 or 100 <= code <= 599):
                raise ValueError('HTTP 状态码缺失或无效')
            if code == 200:
                if status != 'malformed':
                    size, unique, fresh = (row[k] for k in ('items', 'distinct', 'newExposures'))
                    expected = (
                        'empty'
                        if size == 0
                        else 'wrongSize'
                        if size != 3
                        else 'duplicate'
                        if unique != 3
                        else 'exposure'
                        if fresh != 3
                        else 'success'
                    )
                    if status != expected:
                        raise ValueError('返回计数与结果矛盾')
            elif code == 0:
                if status not in ('notSent', 'transport', 'timeout'):
                    raise ValueError('缺少 HTTP 响应')
            elif status != ('refused' if code in (429, 503) else 'httpError'):
                raise ValueError('HTTP 终态不匹配')
            http[code] += 1
        elif status not in ('success', 'timeout', 'refused', 'error', 'notSent'):
            raise ValueError('未知终态')
        counts[status] += 1
        if row['planUs'] != 500000 * row['seq']:
            raise ValueError('计划频率漂移')
        if status == 'notSent':
            if row['sentUs'] != -1 or row['endUs'] < row['planUs']:
                raise ValueError('未发送记录不符')
            continue
        if not row['endUs'] >= row['sentUs'] >= row['planUs']:
            raise ValueError('时间顺序异常')
        lateness.append(row['sentUs'] - row['planUs'])
        latency.append(row['endUs'] - row['sentUs'])
        if status == 'success':
            if row['items'] != 3 or row['distinct'] != 3 or row['newExposures'] != 3:
                raise ValueError('缺位、重复物品或曝光复用')
            success.append(latency[-1])

    def percentiles(xs):
        values = sorted(xs)
        return {str(p): values[math.ceil(p * len(values) / 100) - 1] if values else None for p in (50, 95, 99)}

    elapsed = max(300_000_000, max(row['endUs'] for row in events))
    return {
        'stages': stages(events) if any('path' in r for r in events) else None,
        'planned': 600,
        'sent': len(latency),
        'terminal': dict(counts),
        'http': dict(http),
        'successRps': len(success) * 1e6 / elapsed,
        'successUs': percentiles(success),
        'allSentUs': percentiles(latency),
        'lateUs': percentiles(lateness),
        'full': len(success) == 600,
        'capacity': 'MEASURED',
    }


import os
import re
import shutil
import signal
import subprocess
import time
from contextlib import ExitStack
from hashlib import sha256
from xml.etree import ElementTree

SCENARIOS = {
    '08/cold': {'requires': [], 'fault': None},
    '08/engine': {'requires': ['08/cold'], 'fault': None},
    '08/gateway': {'requires': ['08/engine'], 'fault': None},
    '08/mixed': {'requires': ['08/gateway'], 'fault': 'slow-cold'},
    '08/overload': {'requires': ['08/mixed'], 'fault': 'saturation'},
}
ROOT = Path(__file__).resolve().parents[1]
COLD_MODES = ('off', 'initialize', 'require')
SAMPLES = {'empty': 0, 'short': 2, 'normal': 3, 'missing': 0, 'timeout': 3}


def check(value, reason):
    if not value:
        raise ValueError(reason)


def environment(cache):
    env = {k: v for k, v in os.environ.items() if k in ('PATH', 'HOME', 'USER', 'LANG', 'JAVA_HOME', 'TMPDIR')}
    return dict(
        env,
        MAVEN_ARGS=f'-o -Dmaven.repo.local={cache}',
        NACOS_ADDR='127.0.0.1:1',
        NACOS_DISCOVERY='false',
        JAVA_TOOL_OPTIONS='-XX:ActiveProcessorCount=2 -Xmx768m',
    )


def execute(root, name, args, env, timeout=480):
    with (root / (name + '.log')).open('xb') as log:
        proc = subprocess.Popen(
            args,
            env=env,
            cwd=ROOT,
            stdin=subprocess.DEVNULL,
            stdout=log,
            stderr=subprocess.STDOUT,
            start_new_session=True,
        )
        try:
            return proc.wait(timeout=timeout)
        finally:
            if proc.poll() is None:
                os.killpg(proc.pid, signal.SIGTERM)
                try:
                    proc.wait(timeout=15)
                except subprocess.TimeoutExpired:
                    os.killpg(proc.pid, signal.SIGKILL)
                    proc.wait(timeout=5)


def build(root, env):
    args = [
        'mvn',
        '-o',
        '-B',
        '-DuseFilter=true',
        '-pl',
        'recsys-rec-engine,recsys-gateway',
        '-am',
        'package',
        '-DskipTests',
        'dependency:build-classpath',
        '-Dmdep.outputFile=target/load-deps.txt',
        '-DincludeScope=test',
    ]
    check(execute(root, 'package', args, env) == 0, 'load build failed')


def probe_classpath(target):
    """dependency:build-classpath 只列依赖，测试宿主还需要同轮编译的引擎主类。"""
    return os.pathsep.join([str(target / 'classes'), (target / 'load-deps.txt').read_text().strip()])


def cold(root, resources, env):
    from check_rank_rehearsal import Lab

    target = ROOT / 'recsys-rec-engine/target'
    deps = os.pathsep.join([str(root), probe_classpath(target)])
    check(
        execute(
            root,
            'compile',
            ['javac', '-proc:none', '-cp', deps, '-d', root, ROOT / 'scripts/Batch2ColdProbe.java'],
            env,
        )
        == 0,
        'cold compile',
    )
    rows = []
    with ExitStack() as stack:
        lab = Lab(Path(resources['release']), resources['pin'], Path(resources['bge']), root / 'source', stack)
        lab.prepare()
        lab.sql('CREATE SCHEMA rx_cold')
        for mode in COLD_MODES:
            for name, count in SAMPLES.items():
                # 仅替换本轮专属的空白目录表，保留真实特征和用户行为表作无写入对照。
                lab.sql('DROP TABLE IF EXISTS rx_cold.item')
                if name != 'missing':
                    lab.sql(
                        'CREATE TABLE rx_cold.item AS SELECT item_id,category,popularity FROM item '
                        + 'WHERE category IS NOT NULL ORDER BY item_id LIMIT '
                        + str(count)
                    )
                before = int(lab.sql('SELECT count(*) FROM user_behavior'))
                path = root / f'{mode}-{name}.json'
                args = ['java', '-cp', deps, 'com.recsys.recengine.Batch2ColdProbe', mode, name, path]
                check(
                    execute(
                        root,
                        mode + '-' + name,
                        args,
                        dict(env, PGPASSWORD=lab.pg['PGPASSWORD'], PGPORT=lab.pg['PGPORT']),
                        timeout=45,
                    )
                    == 0,
                    'cold process failed',
                )
                rows.append(
                    dict(
                        json.loads(path.read_text()),
                        before=before,
                        after=int(lab.sql('SELECT count(*) FROM user_behavior')),
                    )
                )
    return rows


def verify_cold(rows):
    check(
        [(r['mode'], r['sample']) for r in rows] == [(m, s) for m in COLD_MODES for s in SAMPLES], 'COLD_COVERAGE'
    )
    check(len({r['pid'] for r in rows}) == 15, 'PROCESS_REUSE')
    for r in rows:
        mode, sample = r['mode'], r['sample']
        state = (
            'DISABLED'
            if mode == 'off'
            else {'empty': 'EMPTY', 'missing': 'UNAVAILABLE', 'timeout': 'TIMEOUT'}.get(sample, 'READY')
        )
        admitted = mode != 'require' or state == 'READY'
        check(
            r['state'] == r['settled'] == state and r['health'] == ('UP' if admitted else 'OUT_OF_SERVICE'),
            'COLD_READINESS',
        )
        check(
            r['reads'] == r['peak'] == int(mode != 'off') and r['active'] == 0 and r['before'] == r['after'],
            'COLD_SIDE_EFFECT',
        )
        check(0 <= r['elapsedMs'] < 30000 and (r['elapsedMs'] >= 5000) == (state == 'TIMEOUT'), 'COLD_TIMEOUT')
        if admitted and sample != 'missing':
            check(
                r['first'] == r['second'] and len(set(r['first'])) == len(r['first']) == SAMPLES[sample],
                'COLD_READ',
            )
        else:
            check('first' not in r and 'second' not in r, 'COLD_NOT_READY')


def matches_methods(doc, classname, tests):
    # 两个网关探针共用注入 @TempDir Path 的方法，Surefire 报告包含形参类型。
    expected = ['compare(Path)'] if classname in ('RecallGatewayProbe', 'MixedGatewayProbe') and tests == 'compare' else tests.split('+')
    cases = doc.findall('testcase')
    return (all(c.attrib['classname'] == 'com.recsys.recengine.' + classname for c in cases)
            and sorted(c.attrib['name'] for c in cases) == sorted(expected))


def suite(root, env, test, options, name):
    module = ROOT / 'recsys-rec-engine/target/surefire-reports'
    start = time.time_ns()
    result = execute(
        root,
        name,
        [
            'mvn',
            '-o',
            '-B',
            '-DuseFilter=true',
            '-pl',
            'recsys-rec-engine',
            '-am',
            'test',
            '-Dsurefire.failIfNoSpecifiedTests=false',
            '-Dtest=' + test,
            '-Dprobe.initialize=true',
            '-Drecsys.behavior.seen-source=db',
            '-Drecsys.recall.cache-budget.share-hot=true',
            *options,
        ],
        env,
        timeout=1000,
    )
    classname, tests = test.split('#')
    xml = module / ('TEST-com.recsys.recengine.' + classname + '.xml')
    check(xml.is_file() and not xml.is_symlink() and xml.stat().st_mtime_ns >= start, 'missing fresh XML')
    shutil.copyfile(xml, root / (name + '.xml'))
    doc = ElementTree.parse(xml).getroot()
    check(
        result == 0
        and matches_methods(doc, classname, tests)
        and all(int(doc.attrib[key]) == 0 for key in ('skipped', 'errors', 'failures')),
        'probe failed or skipped',
    )
    return (root / (name + '.log')).read_text()


def parse_capacity(log):
    def one(pattern):
        (row,) = re.findall(pattern, log)
        return row

    elapsed, full, empty, p95, p99 = map(
        int, one(r'CAPACITY windowMs=(\d+) full=(\d+) empty=(\d+) p95us=(\d+) p99us=(\d+)')
    )
    steps = [
        {
            'mode': m,
            'concurrency': int(c),
            'elapsed': int(t),
            'full': int(f),
            'planned': int(n),
            'empty': int(e),
            'p95': int(x),
            'p99': int(y),
        }
        for m, c, t, f, n, e, x, y in re.findall(
            r'CAPACITY step mode=(\w+) concurrency=(\d+) ms=(\d+) full=(\d+)/(\d+) empty=(\d+) p95us=(\d+) p99us=(\d+)',
            log,
        )
    ]
    return {
        'elapsed': elapsed,
        'full': full,
        'empty': empty,
        'p95': p95,
        'p99': p99,
        'steps': steps,
        'recovered': int(one(r'CAPACITY recovered count=(\d+) ms=')),
    }


def verify_engine(reports):
    check(set(reports) == {'alone', 'parallel'}, 'ENGINE_GROUPS')
    for name, r in reports.items():
        check(
            r['elapsed'] >= 300000
            and r['full'] == 600
            and r['empty'] == 0
            and r['recovered'] == 20
            and 0 < r['p95'] <= r['p99'],
            'ENGINE_WINDOW',
        )
        check(
            len(r['steps']) == 12
            and {(s['mode'], s['concurrency']) for s in r['steps']}
            == {(m, c) for m in ('hit', 'distinct', 'invalidate') for c in (1, 4, 8, 16)},
            'ENGINE_STEPS',
        )
        for s in r['steps']:
            check(
                s['full'] == s['planned'] == s['concurrency'] * 10
                and s['empty'] == 0
                and 0 < s['p95'] <= s['p99'],
                'ENGINE_DEFICIT',
            )
        if name == 'parallel':
            check(r['parallelBuilds'] > 0, 'NO_BACKGROUND')


def engine(root, env):
    import threading
    from concurrent.futures import ThreadPoolExecutor

    from batch2_mixed_background import snapshot

    snapshot(root / 'compile', ['recsys-common', 'recsys-persistence', 'recsys-recall'])
    stop = threading.Event()

    def background():
        cycles = 0
        while not stop.is_set():
            args = [
                'mvn',
                '-B',
                '-o',
                '-f',
                root / 'compile/pom.xml',
                '-pl',
                'recsys-recall',
                '-am',
                'clean',
                'test-compile',
            ]
            check(execute(root, 'compile-' + str(cycles), args, env) == 0, 'concurrent build failed')
            cycles += 1
        return cycles

    groups = {}
    for name in ('alone', 'parallel'):
        with ThreadPoolExecutor(max_workers=1) as pool:
            if name == 'parallel':
                process = pool.submit(background)
            try:
                log = suite(
                    root,
                    env,
                    'RecallCapacityProbe#capacity+controls+steps',
                    [
                        '-Dprobe.requireFull=true',
                        '-Drecsys.cache.feedback-generations=true',
                        '-Drecsys.cache.strict-freshness=true',
                        '-Drecsys.cache.snapshot-namespace=capacity',
                        '-Drecsys.integration.scope=cap08',
                    ],
                    name,
                )
                groups[name] = parse_capacity(log)
            finally:
                if name == 'parallel':
                    stop.set()
            if name == 'parallel':
                groups[name]['parallelBuilds'] = process.result()
    return groups


def rate_window(lab, rate, seconds, start_index=0):
    """开环按单调时钟发出，16 个名额之外的请求保留未发终态，不入无界队列。"""
    import http.client
    import threading
    from concurrent.futures import ThreadPoolExecutor

    start = time.monotonic_ns()
    free = threading.BoundedSemaphore(16)
    issued = set()
    guard = threading.Lock()
    rows = []

    def elapsed():
        return (time.monotonic_ns() - start) // 1000

    def fire(row):
        user = 1 + (start_index + row['seq']) % 600
        row.update(sentUs=elapsed(), status='transport', code=0)
        conn = http.client.HTTPConnection('127.0.0.1', lab.port, timeout=3)
        try:
            conn.request('GET', f'/api/recommend?size=3&userId={user}', headers={'X-Pin': row['member']})
            response = conn.getresponse()
            row['code'] = response.status
            body = response.read(1048577)
            if response.status != 200:
                row['status'] = 'refused' if response.status in (429, 503) else 'httpError'
                return
            row['status'] = 'invalid'
            data = json.loads(body)
            if (
                response.getheader('X-Rehearsal-Instance') != row['member']
                or data['userId'] != user
                or data.get('explain')
            ):
                return
            ids = {v['exposureId'] for v in data['items']}
            if not (len(data['items']) == len(ids) == len({v['itemId'] for v in data['items']}) == 3 and all(ids)):
                row['status'] = 'incomplete'
                return
            with guard:
                if issued.intersection(ids):
                    return
                issued.update(ids)
            row.update(status='success', items=3, exposures=sorted(sha256(v.encode()).hexdigest() for v in ids))
        except TimeoutError:
            row['status'] = 'timeout'
        except (OSError, http.client.HTTPException):
            row['status'] = 'transport'
        finally:
            row['endUs'] = elapsed()
            conn.close()
            free.release()

    with ThreadPoolExecutor(max_workers=16) as pool:
        pending = []
        for i in range(rate * seconds):
            planned = i * 1000000 // rate
            time.sleep(max(0, planned - elapsed()) / 1e6)
            row = {'seq': i, 'planUs': planned, 'member': 'ab'[i % 2]}
            rows.append(row)
            if free.acquire(blocking=False):
                pending.append(pool.submit(fire, row))
            else:
                row.update(sentUs=-1, endUs=elapsed(), status='notSent', code=0)
        for future in pending:
            future.result()
        time.sleep(max(0, seconds * 1000000 - elapsed()) / 1e6)
    return rows


def verify_window(rows, rate, seconds, full=False):
    check(len(rows) == rate * seconds, 'ARRIVAL_COUNT')
    seen = set()
    for i, row in enumerate(rows):
        check(
            row['seq'] == i and row['member'] == 'ab'[i % 2] and row['planUs'] == i * 1000000 // rate,
            'ARRIVAL_DRIFT',
        )
        status = row['status']
        check(
            status in ('success', 'refused', 'notSent', 'transport', 'timeout', 'httpError', 'incomplete'),
            'INVALID_RESPONSE',
        )
        check(
            row['endUs'] >= row['planUs']
            and (row['sentUs'] == -1 if status == 'notSent' else row['planUs'] <= row['sentUs'] <= row['endUs']),
            'ARRIVAL_ORDER',
        )
        if status == 'success':
            ids = row['exposures']
            check(
                row['items'] == 3
                and row['code'] == 200
                and len(ids) == len(set(ids)) == 3
                and not seen.intersection(ids)
                and all(re.fullmatch('[a-f0-9]{64}', v) for v in ids),
                'EXPOSURE_COLLISION',
            )
            seen.update(ids)
        elif full:
            raise ValueError('LOAD_DEFICIT')
    return len(seen) // 3


def gateway(root, env, resources):
    from check_rank_rehearsal import Lab

    (jar,) = (ROOT / 'recsys-gateway/target').glob('recsys-gateway-*[0-9T].jar')
    output = root / 'gateway.json'
    suite(
        root,
        env,
        'RecallGatewayProbe#compare',
        ['-Dprobe.gateway=' + str(jar), '-Dbatch2.gateway=' + str(output)],
        'gateway',
    )
    rows = json.loads(output.read_text())
    check(summarize(rows)['full'], 'initial gateway not full')
    with ExitStack() as stack:
        lab = Lab(Path(resources['release']), resources['pin'], Path(resources['bge']), root / 'dual', stack)
        lab.prepare()
        lab.start()
        version = lab.command(lab.initial)
        dual = rate_window(lab, 2, 300)
        check(all(m['version'] == version for m in lab.ready()['members']), 'changed version')
    return {'single': rows, 'dual': dual}


def mixed(root, env):
    from check_batch2_mixed import analyze

    (jar,) = (ROOT / 'recsys-gateway/target').glob('recsys-gateway-*[0-9T].jar')
    data = {}
    for mode in ('smoke', 'alone', 'background', 'fault'):
        folder = root / mode
        suite(
            root,
            env,
            'MixedGatewayProbe#compare',
            [
                '-Dprobe.gateway=' + str(jar),
                '-Dbatch2.mode=' + mode,
                '-Dbatch2.mixed=' + str(folder),
                '-Drecsys.recall.cache-budget.reject-unavailable-feed=true',
                '-Drecsys.recall.cache-budget.timed-refresh=true',
                '-Drecsys.recall.cache-budget.refresh-ahead-ms=600',
            ],
            mode,
        )
        if mode != 'smoke':
            report = analyze(folder)
            recovery = json.loads((folder / 'recovery.json').read_text())
            data[mode] = {
                'window': json.loads((folder / 'windows.json').read_text()),
                'probes': recovery['probes'],
                'writes': recovery['writes'],
                'activity': report['activity'],
                'active': recovery['samples']['recovered']['recsys.recall.requests.active|VALUE'],
            }
    return data


def verify_mixed(groups):
    from check_batch2_mixed import KINDS

    check(set(groups) == {'alone', 'background', 'fault'}, 'MIXED_GROUPS')
    for mode, doc in groups.items():
        w = doc['window']
        check(
            w['mode'] == mode
            and w['warmup'] == 60
            and len(w['rows']) == 660
            and (w['delayed'] > 0) == (mode == 'fault'),
            'MIXED_WINDOW',
        )
        for i, row in enumerate(w['rows']):
            check(
                row['seq'] == i
                and row['planUs'] == i * 500000
                and row['kind'] == KINDS[i % 10]
                and row['planUs'] <= row['sentUs'] <= row['endUs']
                and row['status'] == 'success',
                'MIXED_TERMINAL',
            )
        stages([r for r in w['rows'] if r['kind'] == 'feed'])
        if mode != 'alone':
            for source in ('builds', 'features'):
                tick = doc['activity'][source]
                check(
                    tick['advanced'] > 0 and tick['heartbeats'] >= 33 and tick['maxGapMs'] <= 10000,
                    'MIXED_BACKGROUND',
                )
        check(doc['probes'] == ['success'] * 20 and doc['writes'] == 66 and doc['active'] == 0, 'MIXED_RECOVERY')


def isolated_worker_caches(root, cache, env, stack):
    """后台两个 Maven 进程仍执行项目原命令，按工作目录选独立缓存，避免并发安装同一 SDK。"""
    import tempfile

    temp = Path(stack.enter_context(tempfile.TemporaryDirectory(prefix='rx08-', dir=root)))
    mvn = shutil.which('mvn')
    check(mvn, 'missing maven')
    for folder in ('compile', 'offline'):
        subprocess.run(
            ['cp', '-cR' if os.uname().sysname == 'Darwin' else '-R', cache, temp / folder],
            check=True,
            timeout=180,
        )
    shim = temp / 'mvn'
    shim.write_text("""#!/usr/bin/env python3
import sys,os
from pathlib import Path
key=Path.cwd().name
if '-f' in sys.argv:
    key=Path(sys.argv[sys.argv.index('-f')+1]).parent.name
if key in ('compile','offline'):
    os.environ['MAVEN_ARGS']='-o -Dmaven.repo.local='+str(Path(__file__).parent/key)
os.execv(os.environ['RX_MVN'],[os.environ['RX_MVN'],*sys.argv[1:]])
""")
    shim.chmod(0o700)
    return dict(env, RX_MVN=mvn, PATH=str(temp) + os.pathsep + env['PATH'])


def pressure(root, resources, env):
    from check_rank_rehearsal import Lab, wait

    with ExitStack() as stack:
        lab = Lab(Path(resources['release']), resources['pin'], Path(resources['bge']), root / 'stress', stack)
        lab.prepare()
        deps = probe_classpath(ROOT / 'recsys-rec-engine/target')
        check(
            execute(
                root,
                'pressure',
                [
                    'javac',
                    '-proc:none',
                    '-cp',
                    deps,
                    '-d',
                    lab.out / 'fixture',
                    ROOT / 'scripts/Batch2Pressure.java',
                ],
                env,
            )
            == 0,
            'compile pressure',
        )
        lab.start()
        version = lab.command(lab.initial)
        folder = lab.out / 'fault'
        samples = []

        def sample():
            import http.client

            for member in 'ab':
                conn = http.client.HTTPConnection('127.0.0.1', lab.ports[member], timeout=3)
                try:
                    conn.request('GET', '/actuator/prometheus')
                    reply = conn.getresponse()
                    check(reply.status == 200, 'metrics')
                    values = [
                        line
                        for line in reply.read().decode().splitlines()
                        if line.startswith(
                            (
                                'recsys_recall_requests_active',
                                'recsys_executor_queued',
                                'hikaricp_connections_pending',
                                'hikaricp_connections_active',
                            )
                        )
                    ]
                    check(values, 'missing active gauges')
                    samples.append({'member': member, 'at': time.monotonic_ns(), 'gauges': values})
                finally:
                    conn.close()

        def flags(key):
            return [folder / (name + '-' + key) for name in 'ab']

        sample()
        groups = {}
        for rate in (2, 4, 8, 16):
            rows = rate_window(lab, rate, 60)
            groups[str(rate)] = rows
            sample()
            if verify_window(rows, rate, 60) != len(rows):
                check(rate > 2, 'initial step failed')
                break
        effects = {}
        # 在私有源上持有短表锁，设置硬超时。仅以实际等待者作为生效证据。
        from concurrent.futures import ThreadPoolExecutor

        with ThreadPoolExecutor(max_workers=2) as pool:
            lock = pool.submit(
                lab.sql,
                "BEGIN; SET LOCAL lock_timeout='1s'; LOCK TABLE item IN ACCESS EXCLUSIVE MODE; SELECT pg_sleep(3); ROLLBACK;",
            )
            wait(
                lambda: (
                    lab.sql(
                        "SELECT count(*) FROM pg_locks WHERE relation='item'::regclass AND mode='AccessExclusiveLock' AND granted"
                    )
                    == '1'
                )
            )
            calls = pool.submit(rate_window, lab, 4, 3)
            time.sleep(1)
            effects['database'] = int(
                lab.sql("SELECT count(*) FROM pg_locks WHERE relation='item'::regclass AND NOT granted")
            )
            lock.result()
            groups['database'] = calls.result()
        check(lab.redis('CLIENT', 'PAUSE', '1000', 'ALL') == 'OK', 'redis pause')
        with ThreadPoolExecutor(max_workers=1) as pool:
            calls = pool.submit(rate_window, lab, 4, 2)
            start = time.monotonic_ns()
            check(lab.redis('PING') == 'PONG', 'redis probe')
            effects['redis'] = (time.monotonic_ns() - start) // 1000
            groups['redis'] = calls.result()
        for marker, label in [('slow', 'external'), ('fill', 'ad')]:
            for path in flags(marker):
                path.touch(exist_ok=False)
            try:
                if label == 'ad':
                    wait(lambda: all(p.exists() for p in flags('rejected')))
                groups[label] = rate_window(lab, 8, 3)
            finally:
                for path in flags(marker):
                    path.unlink()
            if label == 'ad':
                wait(lambda: all(p.exists() for p in flags('available')))
                effects[label] = sum(p.exists() for p in flags('rejected'))
            else:
                effects[label] = sum(p.stat().st_size for p in flags('waited'))
        (folder / 'cache').touch()
        rate_window(lab, 4, 3)
        keys = lab.redis('--scan', '--pattern', 'cache:recommend:v3:*').splitlines()
        check(keys and all(k.startswith('cache:recommend:v3:') for k in keys), 'no cache keys')
        expiry = time.time_ns() // 1000000 + 1000
        for key in keys:
            check(lab.redis('PEXPIREAT', key, str(expiry)) == '1', 'cache disappeared')
        time.sleep(1.1)
        effects['expiry'] = sum(lab.redis('EXISTS', k) == '0' for k in keys)
        groups['expiry'] = rate_window(lab, 8, 3)
        (folder / 'cache').unlink()
        sample()
        stopped = time.monotonic_ns()
        time.sleep(2)
        begin = time.monotonic_ns()
        probes = rate_window(lab, 10, 2)
        for _ in range(6):
            time.sleep(10)
            sample()
        check(all(m['version'] == version for m in lab.ready()['members']), 'overload version drift')
    return {
        'effects': effects,
        'groups': groups,
        'samples': samples,
        'probes': probes,
        'delayNs': begin - stopped,
        'durationNs': samples[-1]['at'] - stopped,
    }


def verify_overload(doc):
    groups = doc['groups']
    rates = [int(k) for k in groups if k.isdigit()]
    check(sorted(rates) == [2, 4, 8, 16][: len(rates)] and rates, 'RAMP_COVERAGE')
    for rate in sorted(rates):
        rows = groups[str(rate)]
        passed = verify_window(rows, rate, 60)
        check(passed == len(rows) or rate != 2 and rate == max(rates), 'UNSAFE_RAMP')
    check(max(rates) == 16 or passed < len(rows), 'EARLY_STOP')
    for label, rate, seconds in [
        ('database', 4, 3),
        ('redis', 4, 2),
        ('external', 8, 3),
        ('ad', 8, 3),
        ('expiry', 8, 3),
    ]:
        verify_window(groups[label], rate, seconds)
        check(doc['effects'][label] > 0, 'INEFFECTIVE_FAULT')
    check(doc['effects']['ad'] == 2 and doc['effects']['redis'] >= 500000, 'POOL_OR_REDIS')
    check(doc['delayNs'] >= 2 * 10**9 and doc['durationNs'] >= 60 * 10**9, 'SHORT_RECOVERY')
    verify_window(doc['probes'], 10, 2, True)
    samples = doc['samples']
    check(len(samples) >= 18 and {s['member'] for s in samples[-2:]} == {'a', 'b'}, 'NO_RECOVERY_GAUGES')
    for sample in samples[-2:]:
        gauges = [r for r in sample['gauges'] if not r.startswith('hikaricp_connections_active')]
        check(gauges and all(float(v.split()[-1]) == 0 for v in gauges), 'PENDING_TASKS')


def run_case(key, root, resources, emit):
    case = key.split('/')[1]
    if not all(
        resources.get(k) and Path(resources[k]).is_dir() for k in ('m2', 'bge', 'release')
    ) or not resources.get('pin'):
        emit('blocked', {'reason': 'CAPACITY_INPUTS_MISSING'})
        return
    if any(
        not shutil.which(name)
        for name in ['postgres', 'redis-server', 'redis-cli', 'pg_restore', 'psql', 'initdb']
    ):
        emit('blocked', {'reason': 'CAPACITY_TOOLS_MISSING'})
        return
    env = environment(resources['m2'])
    target = resources['runId'] + '/08/' + case
    build(root, env)
    emit('ready', {'target': target, 'pin': resources['pin'], 'processors': 2, 'heapMiB': 768})
    with ExitStack() as stack:
        if case in ('engine', 'mixed'):
            env = isolated_worker_caches(root, resources['m2'], env, stack)
        handler = {
            'cold': lambda: cold(root, resources, env),
            'engine': lambda: engine(root, env),
            'gateway': lambda: gateway(root, env, resources),
            'mixed': lambda: mixed(root, env),
            'overload': lambda: pressure(root, resources, env),
        }
        data = handler[case]()
    fault = SCENARIOS[key]['fault']
    if fault:
        effect = data['effects'] if case == 'overload' else {'delayed': data['fault']['window']['delayed']}
        emit(
            'fault',
            {
                'target': target,
                'fault': fault,
                'effective': all(v > 0 for v in effect.values()),
                'effects': effect,
            },
        )
    emit('observed', {'target': target, 'data': data})
    if fault:
        probes = data['probes'] if case == 'overload' else data['fault']['probes']
        emit('disabled', {'target': target, 'effective': False})
        emit('recovered', {'target': target, 'healthy': len(probes) == 20, 'probes': probes})
    (root / 'windows.json').write_text(json.dumps(data, allow_nan=False))


def verify_case(spec, rows):
    try:
        case = rows[0]['binding']['case']
        target = rows[0]['binding']['runId'] + '/08/' + case
        check(all(r['data']['target'] == target for r in rows), 'TARGET_DRIFT')
        check(rows[0]['data']['processors'] == 2 and rows[0]['data']['heapMiB'] == 768, 'CAPACITY_BUDGET')
        data = next(r['data']['data'] for r in rows if r['stage'] == 'observed')
        if case == 'cold':
            verify_cold(data)
        elif case == 'engine':
            verify_engine(data)
        elif case == 'gateway':
            check(summarize(data['single'])['full'], 'GATEWAY_DEFICIT')
            verify_window(data['dual'], 2, 300, True)
        elif case == 'mixed':
            verify_mixed(data)
        elif case == 'overload':
            verify_overload(data)
        else:
            raise ValueError('UNKNOWN_LOAD_CASE')
        if spec['fault']:
            check(
                rows[1]['data']['effects']
                == (data['effects'] if case == 'overload' else {'delayed': data['fault']['window']['delayed']}),
                'EFFECT_DRIFT',
            )
            check(
                rows[-1]['data']['probes'] == (data['probes'] if case == 'overload' else data['fault']['probes']),
                'PROBE_DRIFT',
            )
    except (ValueError, KeyError, TypeError, IndexError, StopIteration):
        return 'FAIL', 'LOAD_INVARIANT_FAILED'
    return 'MEASURED', 'FUNCTIONAL_CHECKS_PASS'


def remaining_case(resources, rows):
    marker = resources['runId'] + '/08/' + rows[0]['binding']['case'] + '/1/'
    found = subprocess.run(['pgrep', '-f', marker], capture_output=True, text=True, timeout=5, check=False)
    check(found.returncode in (0, 1), 'process inspection failed')
    return found.stdout.splitlines()


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('events', type=Path)
    args = parser.parse_args()
    result = summarize(json.loads(args.events.read_text()))
    print(json.dumps(result, allow_nan=False))
    raise SystemExit(0 if result['full'] else 1)
