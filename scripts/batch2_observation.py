"""19 独立复算两台实例完整 15 分钟的累计桶增量。仅接收脱敏文件，不查询共享监控。"""

import argparse
import base64
import itertools
import json
import math
import os
import re
import subprocess
import time
from contextlib import ExitStack
from pathlib import Path
from urllib.parse import urlencode
from urllib.request import ProxyHandler, build_opener

from batch2_identity import LOGIN, owner, port, remaining, run, url, wait
from check_rank_rehearsal import HOST, ROOT, validate


def require(ok):
    if not ok:
        raise ValueError('缺样、桶计数或观测口径不一致')


def quantile(bounds, cumulative, p):
    # 最末一桶为正无穷。未触达有限上界时只能报告前一桶上界。
    target = cumulative[-1] * p
    low, count = 0, 0
    for high, end in zip(bounds, cumulative):
        if end >= target:
            return low + (high - low) * (target - count) / (end - count)
        low, count = high, end
    return bounds[-1]


def reference(window):
    hosts, bounds, start = window['instances'], window['boundsMs'], window['fromMs']
    require(type(start) is int and start >= 0 and window['toMs'] == start + 900000)
    require(len(hosts) == 2 and all(isinstance(h, str) and h for h in hosts) and len(set(hosts)) == 2)
    require(
        bounds
        and all(type(n) in (float, int) and math.isfinite(n) and n > 0 for n in bounds)
        and bounds == sorted(set(bounds))
    )
    samples = {}
    for row in window['samples']:
        key = row['instance'], row['atMs']
        require(key not in samples and row['release'] == window['release'] and window['release'])
        c = row['buckets']
        require(
            len(c) == len(bounds) + 1
            and sorted(c) == c
            and all(type(n) is int and n >= 0 for n in [*c, row['errors']])
            and row['errors'] <= c[-1]
        )
        samples[key] = (c, row['errors'])
    require(len(samples) == 122)
    totals, errors = [0] * (len(bounds) + 1), 0
    for host in hosts:
        previous, last = None, 0
        for at in range(start, start + 900001, 15000):
            require((host, at) in samples)
            current, count = samples[host, at]
            if previous is not None:
                delta = [x - y for x, y in zip(current, previous)]
                require(delta == sorted(delta) and delta[0] >= 0 and 0 <= count - last <= delta[-1])
                totals = [a + b for a, b in zip(totals, delta)]
                errors += count - last
            previous, last = current, count
    n = totals[-1]
    return {
        'requests': n,
        'qps': n / 900,
        'errorRate': errors / n if n else None,
        'p95': quantile(bounds, totals, 0.95) if n else None,
        'p99': quantile(bounds, totals, 0.99) if n else None,
    }


def compare(window):
    expected = reference(window)
    actual = window['observed']
    require(set(actual) == set(expected))
    for key, value in expected.items():
        observed = actual[key]
        if value is None:
            require(observed is None)
        elif key == 'requests':
            require(type(observed) is int and value == observed)
        else:
            require(type(observed) in (float, int) and math.isclose(observed, value, rel_tol=1e-9, abs_tol=1e-9))
    return expected


TEMPO = 'grafana/tempo:2.9.0'
PROM = 'prom/prometheus:v3.5.0'


def http(endpoint):
    require(re.match(r'^http://127\.0\.0\.1:[1-9][0-9]{1,4}/', endpoint))
    with build_opener(ProxyHandler({}), LOGIN['Direct']).open(endpoint, timeout=2) as result:
        data = result.read(2 * 1024 * 1024 + 1)
        require(result.status == 200 and len(data) <= 2 * 1024 * 1024)
        return data


def monitor_network(app):
    """本地 Docker 默认池可能耗尽。由守护进程原子核验 /28 是否空闲，禁止接管已有网络。"""
    from batch2 import local_docker

    if os.getenv('DOCKER_CONFIG'):
        raise ValueError('拒绝 Docker 配置覆盖')
    local_docker()
    require(re.fullmatch('[a-f0-9]{14}', app.nonce) and app.label == 'recsys.authorized=' + app.nonce)
    app.name = 'rx19-' + app.nonce
    # 从 10.224.0.0/12 内按本轮标签选择起点。仅地址重叠可重试，其他错误立即停止。
    for attempt in range(8):
        slot = (int(app.nonce, 16) + attempt) % 65536
        subnet = f'10.{224 + slot // 4096}.{slot // 16 % 256}.{slot % 16 * 16}/28'
        result = subprocess.run(
            ['docker', '--host', 'unix:///var/run/docker.sock', 'network', 'create', '--driver', 'bridge',
             '--subnet', subnet, '--label', app.label, app.name],
            text=True, capture_output=True, timeout=30, check=False,
        )
        if result.returncode:
            if 'overlap' in result.stderr.lower():
                continue
            raise RuntimeError('监控独占网络创建失败')
        network = result.stdout.strip()
        require(re.fullmatch('[0-9a-f]{64}', network))
        app.stack.callback(app.remove, 'network', network)
        return network
    raise RuntimeError('监控独占子网冲突')


def pair(app, lab, instrumented):
    """Tempo 仅用本轮独占地址，Prometheus 只读本批两个目标，禁止启用共享告警和外部写出。"""
    network = monitor_network(app)
    tempo, otlp, prom = port(), port(), port()
    config = app.directory / 'tempo.yml'
    config.write_bytes((ROOT / 'docker/monitoring/tempo.yaml').read_bytes())
    collector = app.container(
        '-p',
        f'127.0.0.1:{tempo}:3200',
        '-p',
        f'127.0.0.1:{otlp}:4318',
        '--mount',
        f'type=bind,src={config},dst=/tmp/tempo.yml,readonly',
        '--tmpfs',
        '/var/tempo:mode=1777',
        TEMPO,
        '-config.file=/tmp/tempo.yml',
        '-reporting.enabled=false',
    )
    lab.common.update(
        MANAGEMENT_TRACING_ENABLED='true', TRACING_SAMPLE='1.0', OTLP_ENDPOINT=url(otlp) + '/v1/traces'
    )
    wait(lambda: http(url(tempo) + '/ready'), 'Tempo')
    attach(lab, instrumented)
    lab.start()
    jobs = app.directory / 'prom.yml'
    targets = [{'targets': [f'host.docker.internal:{lab.ports[n]}'], 'labels': {'node': n}} for n in 'ab']
    jobs.write_text(
        json.dumps(
            {
                'scrape_configs': [
                    {
                        'job_name': 'isolated19',
                        'metrics_path': '/actuator/prometheus',
                        'scrape_interval': '5s',
                        'scrape_timeout': '2s',
                        'static_configs': targets,
                    }
                ]
            }
        )
    )
    monitor = app.container(
        '-p',
        f'127.0.0.1:{prom}:9090',
        '--mount',
        f'type=bind,src={jobs},dst=/tmp/prom.yml,readonly',
        '--tmpfs',
        '/prometheus:mode=1777',
        PROM,
        '--config.file=/tmp/prom.yml',
        '--storage.tsdb.path=/prometheus',
    )

    def ready():
        targets = json.loads(http(url(prom) + '/api/v1/targets'))['data']['activeTargets']
        return len(targets) == 2 and {t['labels']['node'] for t in targets if t['health'] == 'up'} == {'a', 'b'}

    wait(ready, 'Prometheus')
    return url(tempo), url(prom), [network, collector, monitor]


# 只保留服务、模板、身份和时间。追踪号、操作名或父链不明时整棵树拒绝。
def identifier(raw, size):
    if re.fullmatch('[0-9a-f]{' + str(size * 2) + '}', raw):
        value = bytes.fromhex(raw)
    else:
        value = base64.b64decode(raw, validate=True)
    require(len(value) == size and any(value))
    return value.hex()


def trace_tree(trace, response):
    tree = {}
    batches = response.get('batches', response.get('resourceSpans'))
    require(batches and trace == identifier(trace, 16))
    for batch in batches:
        (service,) = [
            row['value']['stringValue'] for row in batch['resource']['attributes'] if row['key'] == 'service.name'
        ]
        require(service in {'recsys-gateway', 'recsys-rec-engine', 'recsys-content-service'})
        for group in batch.get('scopeSpans', batch.get('instrumentationLibrarySpans')):
            for span in group['spans']:
                require(identifier(span['traceId'], 16) == trace)
                key = identifier(span['spanId'], 8)
                parent = identifier(span['parentSpanId'], 8) if span.get('parentSpanId') else None
                require(
                    key not in tree
                    and span.get('status', {}).get('code', 0) in (0, 1, 'STATUS_CODE_OK', 'STATUS_CODE_UNSET')
                )
                start, end = int(span['startTimeUnixNano']), int(span['endTimeUnixNano'])
                require(0 < start <= end)
                attributes = {a['key']: a['value'].get('stringValue') for a in span.get('attributes', [])}
                grpc = attributes.get('rpc.system') == 'grpc' or 'BatchGetItems' in span['name']
                operation = 'BatchGetItems' if grpc else 'GET /api/recommend'
                tree[key] = {
                    'parent': parent,
                    'service': service,
                    'startNs': start,
                    'endNs': end,
                    'operation': operation,
                }
    return tree


def verify_tree(trace, tree):
    require(trace == identifier(trace, 16) and 0 < len(tree) <= 300)
    (root,) = [key for key, node in tree.items() if node['parent'] is None]
    require(tree[root]['service'] == 'recsys-gateway')
    for key, node in tree.items():
        require(
            identifier(key, 8) == key
            and 0 < node['startNs'] <= node['endNs']
            and node['operation'] in ('GET /api/recommend', 'BatchGetItems')
            and node['service'] in ('recsys-rec-engine', 'recsys-gateway', 'recsys-content-service')
        )
        if node['service'] == 'recsys-content-service':
            require(node['parent'] in tree and tree[node['parent']]['operation'] == 'BatchGetItems')
        visited = set()
        current = key
        while current is not None:
            require(current in tree and current not in visited)
            visited.add(current)
            current = tree[current]['parent']
        require(root in visited)
    require(any(n['service'] == 'recsys-rec-engine' for n in tree.values()))
    return any(
        node['service'] == 'recsys-content-service'
        and node['operation'] == 'BatchGetItems'
        and tree[node['parent']]['service'] == 'recsys-rec-engine'
        for node in tree.values()
    )


def verify_incident(history, health):
    """按真实分钟采集与网关响应、两个相互独立的事件、原号认领分别核对。"""
    signals, audit = history['signals'], history['audit']
    require(history['key'] == 'service:membership' and len(health) == 10 and len(signals) == 5)
    require(len({(r['pid'], r['gateway'], r['boot'], r['release']) for r in health}) == 1)
    require([r['denied'] for r in health] == [False, True, True, True, True, False, False, True, False, False])
    for sample in health:
        require(sample['status'] == (500 if sample['denied'] else 200) and sample['key'] == history['key'])
    for ref, pos in zip(signals, [2, 4, 5, 7, 8]):
        request = health[pos]
        require(
            ref['at_ms'] <= request['at'] * 1000 <= ref['at_ms'] + 5000
            and ref['slot'] == ref['at_ms'] // 60000
            and ref['outcome'] == ('FAIL' if request['denied'] else 'PASS')
        )
    require([s['slot'] for s in signals] == list(range(signals[0]['slot'], signals[0]['slot'] + 5)))
    require(
        [row['operation'] for row in audit]
        == ['OPEN', 'CLAIM', 'CLAIM', 'command', 'command', 'TRANSFER', 'RESOLVE', 'OPEN', 'RESOLVE']
    )
    require(
        [row['decision'] for row in audit]
        == [
            'COMPLETED',
            'COMPLETED',
            'REJECTED',
            'ALLOW',
            'ALLOW',
            'COMPLETED',
            'COMPLETED',
            'COMPLETED',
            'COMPLETED',
        ]
    )
    a, b = audit[1:3]
    require(
        a['actor'] != b['actor'] and a['command_id'] and b['command_id'] and a['command_id'] != b['command_id']
    )
    require({(r['actor'], r['command_id']) for r in [a, b]} == {(r['actor'], r['command_id']) for r in audit[3:5]})
    require(audit[5]['actor'] == a['actor'] and audit[6]['actor'] == b['actor'])
    require(
        all(row['resource'] == audit[0]['resource'] for row in audit[:7])
        and audit[0]['resource'] != audit[7]['resource'] == audit[8]['resource']
    )
    require(all(x['recorded_at'] <= y['recorded_at'] for x, y in itertools.pairwise(audit)))


SCENARIOS = {
    '19/collect': {'requires': [], 'fault': None},
    '19/compare': {'requires': ['19/collect'], 'fault': None},
    '19/incident': {'requires': ['19/compare'], 'fault': 'membership'},
}


def private_env():
    return {k: v for k, v in os.environ.items() if k in ('HOME', 'TMPDIR', 'PATH', 'USER', 'LANG', 'JAVA_HOME')}


def compile_monitor(cache):
    modules = 'recsys-rec-engine,recsys-content-service,recsys-gateway'
    run(
        'mvn',
        '-B',
        '-o',
        '-Dmaven.repo.local=' + str(cache),
        '-pl',
        modules,
        '-am',
        'package',
        '-DskipTests',
        'dependency:build-classpath',
        '-Dmdep.outputFile=target/obs-deps.txt',
        '-DincludeScope=test',
        env=private_env(),
        timeout=420,
    )


def attach(lab, instrumented):
    # 保留无插桩基线。演练插桩只装入本轮的两套临时 PropertiesLauncher 类路径。
    client = lab.out / 'fixture'
    server = lab.out / 'collector'
    if instrumented:
        for module, name, target in [
            ('recsys-rec-engine', 'Client', client),
            ('recsys-content-service', 'Server', server),
        ]:
            deps = (ROOT / module / 'target/obs-deps.txt').read_text().strip()
            run(
                'javac',
                '-proc:none',
                '-cp',
                deps,
                '-d',
                str(target),
                str(ROOT / f'scripts/Batch2Grpc{name}.java'),
                env=private_env(),
            )
    (jar,) = (ROOT / 'recsys-content-service/target').glob('recsys-content-service-*[0-9T].jar')
    grpc = port()
    lab.ports['content'] = port()
    lab.common.update(BATCH2_GRPC_TRACING=str(instrumented).lower())
    args = [
        'java',
        '-XX:ActiveProcessorCount=2',
        '-Xmx384m',
        '-Duser.home=' + str(lab.work),
        '-Dloader.path=' + str(server),
        '-cp',
        jar,
        'org.springframework.boot.loader.launch.PropertiesLauncher',
    ]
    env = dict(
        lab.common,
        **lab.common_db,
        PATH=os.environ['PATH'],
        HOME=lab.work,
        SERVER_ADDRESS=HOST,
        SERVER_PORT=lab.ports['content'],
        GRPC_SERVER_PORT=grpc,
        GRPC_SERVER_ADDRESS=HOST,
    )
    service = lab.launch('content', args, {k: str(v) for k, v in env.items()})

    def check_content():
        require(service.poll() is None)
        return 'Started ContentServiceApplication' in lab.logs('content')

    wait(check_content, 'content')
    # 两组均只预热发布索引，避免首次索引装载占用召回预算，不发请求或制造曝光。
    lab.common_db.update(
        CONTENT_SERVING_MODE='grpc', CONTENT_GRPC='static://127.0.0.1:' + str(grpc),
        RECSYS_RECALL_BUNDLE_WARMUP='true',
    )


def install(lab):
    # 独占库中授权按表拆分，应用角色不能写入外部追踪和发布数据。
    migration = (ROOT / 'recsys-console/src/main/resources/db/observation/V001__observation.sql').read_text()
    lab.sql(
        migration
        + """
        CREATE ROLE obs_ingest;
        CREATE ROLE obs_publish;
        CREATE ROLE obs_app;
        GRANT INSERT ON obs_trace TO obs_ingest;
        GRANT INSERT ON obs_release,obs_feed,obs_duty,obs_slo TO obs_publish;
        GRANT SELECT ON obs_trace,obs_release,obs_feed,obs_duty,obs_slo TO obs_app;
        GRANT SELECT, INSERT, UPDATE ON obs_signal,obs_signal_cursor,obs_incident,obs_command,obs_timeline,obs_audit TO obs_app;
    """
    )


def publish(lab, version):
    import uuid

    require(str(uuid.UUID(version)) == version)
    lab.sql(f"""SET ROLE obs_publish;
       INSERT INTO obs_release VALUES('local48','engine',(extract(epoch from clock_timestamp())*1000)::bigint,'{version}');
       INSERT INTO obs_feed VALUES ('local48','release','engine',now()+interval '1 hour');
       INSERT INTO obs_duty VALUES ('local48','service:membership','role1','user0','team0'),
                                   ('local48','service:membership','role2','user1','team1');
    """)


def record(lab, trees):
    # 只归档授权模板。禁止拼接未经检查的外部标签、路径或用户内容。
    for trace, tree in trees.items():
        verify_tree(trace, tree)
        (key,) = [k for k, v in tree.items() if not v['parent']]
        manifest = {
            k: {
                'service': v['service'],
                'operation': v['operation'],
                'resource': 'recommend',
                'startNs': str(v['startNs']),
            }
            for k, v in tree.items()
        }
        start = min(v['startNs'] for v in tree.values())
        end = max(v['endNs'] for v in tree.values())
        encoded = base64.b64encode(json.dumps(manifest).encode()).decode()
        lab.sql(f"""SET ROLE obs_ingest;
            INSERT INTO obs_trace VALUES('local48','{trace}',{int(start)},{int(end)},'{key}',
            convert_from(decode('{encoded}','base64'),'UTF8')::jsonb,now()+interval '30 minutes')""")
    rows = lab.sql("SET ROLE obs_app; SELECT trace_id FROM obs_trace WHERE scope='local48'").splitlines()
    require(set(rows) == set(trees))


def prom_sample(prom):
    query = 'recsys_recommend_duration_seconds_bucket{job="isolated19"}'
    reply = json.loads(http(prom + '/api/v1/query?' + urlencode({'query': query})))
    require(reply['status'] == 'success' and reply['data']['resultType'] == 'vector')
    grouped = {m: {} for m in 'ab'}
    for entry in reply['data']['result']:
        labels = entry['metric']
        bins = grouped[labels['node']]
        key = labels['le']
        require(key not in bins and labels['rank'] == 'onnx' and labels['outcome'] == 'ok')
        bins[key] = int(entry['value'][1])
    return grouped


def query_trace(tempo, trace):
    require(identifier(trace, 16) == trace)
    return trace_tree(trace, json.loads(http(tempo + '/api/traces/' + trace)))


def clean_check(path):
    result = []
    for line in path.read_text().splitlines():
        row = json.loads(line)
        if row['event'] in ('process', 'stopped'):
            result.append({k: row[k] for k in ('event', 'name', 'pid')})
    return result


def check_processes(events, names):
    started = {row['name']: row['pid'] for row in events if row['event'] == 'process'}
    ended = {row['name']: row['pid'] for row in events if row['event'] == 'stopped'}
    require(
        set(started) == set(names)
        and started == ended
        and len(events) == 2 * len(names)
        and len(set(started.values())) == len(started)
    )


def sample_pages(lab, version, quick):
    """保留原始失败与全部断言，仅补齐运行器丢弃的脱敏页面诊断。"""
    from ops1_capture import window

    try:
        if quick:
            lab.ids, lab.traces = set(), set()
            lab.pages('test', version, [('a', 7), ('b', 10)])
        else:
            window(lab, version)
    except ValueError as error:
        page = error.args[0] if error.args else None
        if isinstance(page, dict) and isinstance(page.get('items'), list):
            trace = page.get('traceId')
            lab.log('page-rejected', items=len(page['items']), explain=bool(page.get('explain')),
                    traceLength=len(trace) if isinstance(trace, str) else 0,
                    duplicate=isinstance(trace, str) and trace in lab.traces)
        raise


def collect(root, resources, instrumented=True, quick=False):
    from ops1_capture import WindowLab
    from ops1_window import export

    root.mkdir(mode=0o700)
    with ExitStack() as stack:
        lab = WindowLab(Path(resources['release']), resources['pin'], Path(resources['bge']), root / 'lab', stack)
        lab.prepare()
        install(lab)
        app = LOGIN['IsolatedLogin'](lab.work, url(port()))
        app.nonce = owner(resources['runId'], 'observation', root.name)
        app.label = 'recsys.authorized=' + app.nonce
        stack.enter_context(app.stack)
        tempo, prom, containers = pair(app, lab, instrumented)
        version = lab.command(lab.initial)
        publish(lab, version)
        sample_pages(lab, version, quick)
        time.sleep(10)
        target = lab.out / 'events.jsonl'
        events = [json.loads(line) for line in target.read_text().splitlines()]
        requests = [e for e in events if e['event'] == 'request' and e['stage'] != 'warmup']
        members = {r['page']['traceId']: r['member'] for r in requests}
        trees = {trace: query_trace(tempo, trace) for trace in members}
        record(lab, trees)
        prom_bins = prom_sample(prom)
        result = {
            'target': version,
            'containers': containers,
            'members': members,
            'trees': trees,
            'prom': prom_bins,
            'instrumented': instrumented,
        }
        if not quick:
            result['window'] = export(events)
        validate(lab.root, resources['pin'], lab.bge)
    result['processes'] = clean_check(target)
    return result


def verify_collection(doc):
    window = doc['window']
    require(window['release'] == doc['target'] and doc['instrumented'] is True)
    require(len(doc['containers']) == 3 and len(set(doc['containers'])) == 3)
    check_processes(doc['processes'], ('a', 'b', 'edge', 'db', 'cache', 'content'))
    require(set(doc['members']) == set(doc['trees']) and len(doc['trees']) == 120)
    require(all(list(doc['members'].values()).count(name) == 60 for name in 'ab'))
    require(sum(verify_tree(trace, tree) for trace, tree in doc['trees'].items()) >= 1)
    for node in 'ab':
        series = doc['prom'][node]
        edges = sorted((float(k), v) for k, v in series.items())
        require([n * 1000 for n, v in edges[:-1]] == window['boundsMs'] and edges[-1][0] == math.inf)
        (tail,) = [s for s in window['samples'] if s['atMs'] == window['toMs'] and s['instance'] == node]
        require([v for n, v in edges] == tail['buckets'])
    return compare(window)


def regressions(cache):
    from xml.etree import ElementTree

    names = ['ObservationPostgresTest', 'SystemObservationHttpTest']
    when = time.time_ns()
    run(
        'mvn',
        '-o',
        '-B',
        '-Dmaven.repo.local=' + str(cache),
        '-pl',
        'recsys-console',
        '-am',
        'test',
        '-Dsurefire.failIfNoSpecifiedTests=false',
        '-Dtest=' + ','.join(names),
        env=private_env(),
        timeout=420,
    )
    cases = {}
    for name in names:
        (p,) = (ROOT / 'recsys-console/target/surefire-reports').glob('TEST-*.' + name + '.xml')
        require(not p.is_symlink() and p.stat().st_mtime_ns >= when)
        suite = ElementTree.parse(p).getroot()
        require(
            int(suite.attrib['tests']) > 0
            and all(int(suite.attrib[k]) == 0 for k in ('skipped', 'errors', 'failures'))
        )
        cases[name] = [e.attrib['name'] for e in suite.findall('testcase')]
    return cases


def remaining_case(resources, rows):
    case = rows[0]['binding']['case']
    pending = []
    if case == 'collect':
        labels = [owner(resources['runId'], 'observation', k) for k in ('default', 'traced')]
        pending = remaining(run, labels, [])
    # 启动和第一条采集之间异常也要可查，只匹配该批次的临时进程。
    marker = resources['runId'] + '/19/' + case + '/1/'
    result = subprocess.run(['pgrep', '-f', marker], capture_output=True, text=True, timeout=5, check=False)
    require(result.returncode in (0, 1))
    pending.extend(result.stdout.splitlines())
    for row in rows:
        tracked = {}
        for event in row['data'].get('processes', []):
            if event['event'] == 'process':
                tracked[event['name']] = event['pid']
            elif tracked.get(event['name']) == event['pid']:
                del tracked[event['name']]
        pending.extend(tracked.values())
    return pending


def run_case(key, root, resources, emit):
    import shutil

    if any(
        not shutil.which(tool)
        for tool in ('psql', 'pg_restore', 'initdb', 'postgres', 'pg_isready', 'redis-server', 'redis-cli')
    ):
        emit('blocked', {'reason': 'OBSERVATION_PRIVATE_BINARIES_REQUIRED'})
        return
    if not all(Path(resources[name]).is_dir() for name in ('release', 'bge', 'm2')):
        emit('blocked', {'reason': 'OBSERVATION_RELEASE_REQUIRED'})
        return
    if key == '19/collect':
        for image in (TEMPO, PROM):
            if subprocess.run(
                ['docker', 'image', 'inspect', image], capture_output=True, timeout=10, check=False
            ).returncode:
                emit('blocked', {'reason': 'MONITOR_IMAGES_REQUIRED'})
                return
        compile_monitor(resources['m2'])
        baseline = collect(root / 'default', resources, instrumented=False, quick=True)
        emit('ready', baseline)
        doc = collect(root / 'traced', resources)
        (root / 'trace-joins.json').write_text(json.dumps(doc, allow_nan=False))
        emit('observed', doc)
    elif key == '19/compare':
        # 只从同批前置事件读取，核场景绑定并重新验算，报告文件不能指定外部目标。
        log = root.parents[1] / 'collect/1/events.jsonl'
        require(not log.is_symlink() and log.resolve() == log)
        rows = [json.loads(line) for line in log.read_text().splitlines()]
        require([r['stage'] for r in rows] == ['begin', 'ready', 'observed', 'closed'])
        require(
            all(r['binding']['runId'] == resources['runId'] and r['binding']['case'] == 'collect' for r in rows)
        )
        doc = rows[2]['data']
        result = verify_collection(doc)
        emit('ready', {'target': doc['target'], 'window': doc['window']})
        suites = regressions(resources['m2'])
        (root / 'series-diff.json').write_text(json.dumps(result, allow_nan=False))
        emit('observed', {'target': doc['target'], 'result': result, 'suites': suites})
    elif key == '19/incident':
        from ops1_incident import main

        path = root / 'incident'
        main(resources['release'], resources['pin'], resources['bge'], path, resources['m2'])
        events = [json.loads(s) for s in (path / 'events.jsonl').read_text().splitlines()]
        health = [e for e in events if e['event'] == 'health']
        history = json.loads((path / 'incident-history.json').read_text())
        target = health[0]['release']
        emit('ready', {'target': target, 'initial': health[0], 'processes': clean_check(path / 'events.jsonl')})
        emit(
            'fault',
            {
                'target': target,
                'fault': 'membership',
                'effective': health[1]['status'] == 500,
                'denied': health[1],
            },
        )
        emit('observed', {'target': target, 'history': history, 'health': health})
        emit('disabled', {'target': target, 'effective': health[-2]['denied']})
        emit('recovered', {'target': target, 'healthy': health[-1]['status'] == 200, 'last': health[-1]})
    else:
        raise ValueError('unknown observation scenario')


def verify_case(spec, rows):
    try:
        case = rows[0]['binding']['case']
        ready = rows[0]['data']
        observed = next(r['data'] for r in rows if r['stage'] == 'observed')
        if case == 'collect':
            require(
                ready['instrumented'] is False
                and len(ready['trees']) == 2
                and set(ready['members'].values()) == {'a', 'b'}
                and ready['target'] != observed['target']
            )
            check_processes(ready['processes'], ('a', 'b', 'edge', 'db', 'cache', 'content'))
            for trace, tree in ready['trees'].items():
                verify_tree(trace, tree)
            require(verify_collection(observed)['requests'] == 120)
        elif case == 'compare':
            require(ready['target'] == observed['target'] and compare(ready['window']) == observed['result'])
            require(set(observed['suites']) == {'ObservationPostgresTest', 'SystemObservationHttpTest'})
            require(all(observed['suites'].values()))
        elif case == 'incident':
            check_processes(ready['processes'], ('a', 'b', 'edge', 'db', 'cache'))
            health = observed['health']
            require(
                rows[0]['data']['initial'] == health[0]
                and rows[1]['data']['denied'] == health[1]
                and rows[-1]['data']['last'] == health[-1]
                and ready['target'] == health[0]['release']
            )
            verify_incident(observed['history'], health)
        else:
            raise ValueError()
    except (ValueError, TypeError, KeyError, AttributeError, IndexError, StopIteration):
        return 'FAIL', 'OBSERVATION_DISCREPANCY'
    return 'PASS', 'ISOLATED_MONITOR_REPLAY'


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('window', type=Path)
    print(json.dumps(compare(json.loads(parser.parse_args().window.read_text())), allow_nan=False))
