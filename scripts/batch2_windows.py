"""22 从分区原文复算每个用户、热度、绝对过期和切读，禁止将汇总差值当明细。"""
import csv
import hashlib
import json
import os
import subprocess
import signal
from collections import Counter, defaultdict
from pathlib import Path

PROJECT = Path(__file__).resolve().parents[1]
SCENARIOS = {
    '22/window': dict(requires=[], fault=None),
    '22/oracle': dict(requires=[], fault=None),
    '22/switch': dict(requires=['22/window'], fault=None),
    '22/restore': dict(requires=['22/window'], fault='checkpoint'),
}
SOURCE = '6481a03d-37c1-4fc4-969c-e72e3fe1079b'
END = 1798718400000
STREAM = '180ecb90255541b90aeed3439582f2fa3e983d33ab279c93372fa184eb92bc04'


def require(ok, message):
    if not ok:
        raise ValueError(message)


def digest(obj):
    return hashlib.sha256(json.dumps(obj, ensure_ascii=False, sort_keys=True, allow_nan=False,
                                     separators=(',', ':')).encode()).hexdigest()


def unique(events, source, watermark=0):
    """保留原始字节，不能在解析再编码后才判重。"""
    seen, result, offsets = {}, [], [0, 0]
    for row in events:
        p = row['partition']
        require(type(p) is int and p in (0, 1) and offsets[p] == row['offset'], '分区位点不连续')
        offsets[p] += 1
        payload = row['payload']
        event = json.loads(payload)
        key, body = event['eventId'], event['behavior']
        require(event['origin'] == 'BEHAVIOR_POST' and source == event['sourceId']
                and key == source+':user_behavior:'+event['behaviorId'] and row['key'] == body['userId'], '来源不符')
        if key in seen:
            require(seen[key] == payload, '同号异文')
            continue
        if body['ts'] > watermark:
            seen[key] = payload
            result.append(body)
    return result, offsets


def window(events, catalog, end, width=600000):
    hot, users = Counter(), defaultdict(Counter)
    for e in events:
        if end-width <= e['ts'] < end:
            value = e['value']
            weight = {'CLICK': 1., 'LIKE': 2., 'PLAY': 0., 'IMPRESSION': 0.,
                      'RATING': float(value) if 4 <= value <= 5 else 0.}[e['action']]
            if weight > 0:
                item = e['itemId']
                hot[item] += weight
                if catalog.get(item):
                    users[e['userId']][catalog[item]] += 1
    return dict(end=end, hot=hot, users=users)


def compare(read, snapshot, identity):
    end = snapshot['end']
    expires = end+120000
    users = snapshot['users']
    expiry = {user: expires for user in users}
    expiry.update(hot=expires if snapshot['hot'] else -2, users=expires if users else -2)
    require(read == dict(snapshot, control=dict(identity=identity, digest=digest(snapshot),
            end=str(end), expires=str(expires)), members=sorted(users), expires=expiry), '窗口成员、绝对过期或控制摘要不符')


def inputs(data):
    folder = Path(data)
    raw = (folder/'labs/events/stream.jsonl').read_bytes()
    catalog = folder/'business/item.csv'
    require(hashlib.sha256(catalog.read_bytes()).hexdigest() ==
            'fabe8d8e084ac4481b29ef074932f2598511b05951b97de590fd93af6c669525', '目录漂移')
    with catalog.open() as stream:
        categories = {row['item_id']: row['category'] for row in csv.DictReader(stream)}
    items = {r['itemId'] for r in unique(map(json.loads, raw.splitlines()), SOURCE)[0]}
    return dict(stream=raw.decode(), categories={i: categories[i] for i in items if i in categories})


def samples(data):
    raw = data['stream']
    require(hashlib.sha256(raw.encode()).hexdigest() == STREAM, '输入字节漂移')
    events, offsets = unique(map(json.loads, raw.splitlines()), SOURCE)
    require(offsets == [1027, 1027] and len(events) == 2000 and len(data['categories']) >= 19, '样本不全')
    return events


def label(run, key):
    return 'rx' + hashlib.sha256((run+'/'+key).encode()).hexdigest()[:18]


def remaining_case(resources, rows):
    b = rows[0]['binding']
    owner = label(resources['runId'], b['item']+'/'+b['case'])
    proc = subprocess.run(['pgrep', '-f', 'recsys.owner='+owner], capture_output=True, text=True, timeout=5)
    require(proc.returncode in (0, 1), '进程复核失败')
    ids = subprocess.check_output(['docker', 'ps', '-aq', '--filter', 'label=recsys.owner='+owner],
                                  text=True, timeout=10)
    return proc.stdout.splitlines()+ids.splitlines()


def execute(argv, log, seconds, env):
    with log.open('xb') as output:
        proc = subprocess.Popen(argv, cwd=PROJECT, env=env, start_new_session=True, stdout=output, stderr=output)
        try:
            require(proc.wait(timeout=seconds) == 0, '宿主异常退出')
        finally:
            if proc.poll() is None:
                os.killpg(proc.pid, signal.SIGTERM)
                try:
                    proc.wait(timeout=15)
                except subprocess.TimeoutExpired:
                    os.killpg(proc.pid, signal.SIGKILL)
                    proc.wait(timeout=10)


def compile_host(root, resources, modules, host, owner):
    env = {k: v for k, v in os.environ.items() if k in ('HOME', 'PATH', 'TMPDIR', 'USER', 'JAVA_HOME', 'LANG')}
    env['MAVEN_OPTS'] = '-XX:ActiveProcessorCount=2'
    execute(['mvn', '-B', '-o', '-Dmaven.repo.local='+resources['m2'], '-pl', ','.join(modules), '-am',
             '-DskipTests', 'test-compile', 'dependency:build-classpath', '-DincludeScope=test',
             '-Dmdep.outputFile=target/'+owner+'.txt', '-Drecsys.owner='+owner], root/'compile.log', 420, env)
    # 行为模块的 test-support 是同次 process-classes 打出的引擎主类和资源。
    # 联合宿主已直接加载引擎 classes，保留两份会让 classpath* 重复注册 Mapper。
    support = PROJECT/'recsys-rec-engine/target/test-support'
    cp = [str(root)]
    for name in modules:
        base = PROJECT/name/'target'
        cp += [str(base/'test-classes'), str(base/'classes')]
        for entry in (base/(owner+'.txt')).read_text().strip().split(os.pathsep):
            artifact = Path(entry)
            if ('recsys-rec-engine' in modules and artifact.parent == support
                    and artifact.match('recsys-rec-engine-*-test-support.jar')):
                continue
            if entry:
                cp.append(entry)
    path = os.pathsep.join(dict.fromkeys(cp))
    execute(['javac', '-J-XX:ActiveProcessorCount=2', '-J-Drecsys.owner='+owner, '-proc:none', '-cp', path, '-d', str(root),
             str(PROJECT/'scripts'/(host+'.java'))], root/'javac.log', 60, env)
    return env, ['java', '-Xmx1024m', '-XX:ActiveProcessorCount=2', '-Drecsys.owner='+owner,
                 *['--add-opens=java.base/'+name+'=ALL-UNNAMED' for name in
                   ('java.util', 'java.lang', 'java.io', 'java.nio', 'sun.nio.ch', 'java.time')], '-cp', path]


def analyse(mode, seed, report):
    readings = report['windows']
    require(report[mode]['topic'].startswith('behavior-accepted-v1.test-'), '非独占主题')
    if mode in ('oracle', 'window'):
        rows = samples(seed)
        catalog = seed['categories']
        require(digest(catalog) == '2c40d5d4ecc70f54990711b919fb5c85e4b20470f5b4d242d06e9f8e7ee3c402',
                '类别映射漂移')
        if mode == 'oracle':
            require(len(readings) == 60 and report['conflict']['end'] == 0
                    and report['weak']['end'] > 0 and report['boundary']['end'] > 0, '缺少边界或冲突样本')
            for i, read in enumerate(readings):
                require(read == window(rows, catalog, END+(i-29)*20000), '历史逐键不等')
        else:
            require(len(readings) == 31 and report['next'] == [1058, 1058] and report['source'].endswith(':2'),
                    '分区未追平')
            identity = '|'.join([report[mode]['topic'], 'group-'+report['projection'], report['projection'],
                report[mode]['namespace'], SOURCE, 'true', '600000', '20000', '30000', '120000', '3000',
                report['source'], 'feedback=v2', 'dedup=all-actions-v1'])
            require(hashlib.sha256(identity.encode()).hexdigest() == report['identity'], '作业指纹漂移')
            require(len(report['markers'])==62, '缺分区水位')
            for i, marker in enumerate(report['markers']):
                stop=readings[0]['end']+i//2*20000
                require(marker['partition']==i%2 and marker['next']==1028+i//2
                        and marker['eventMs']==stop+30001 and stop<=marker['ackMs']<stop+120000,'实钟或水位漂移')
            for i, read in enumerate(readings):
                ref = window(rows, catalog, END+i*20000)
                ref['end'] = readings[0]['end']+i*20000
                compare(read, ref, report['identity'])
            require(report[mode]['end'] == readings[-1]['end'] and readings[0]['end'] % 20000 == 0, '非整窗')
        return [dict(end=r['end'], hot=sum(r['hot'].values()), users=len(r['users']),
                     categories=sum(sum(c.values()) for c in r['users'].values()), diff=0) for r in readings]
    if mode == 'switch':
        require(len(readings) == 6 and readings[0]['pid'] != readings[1]['pid'], '缺两实例')
        for n, read in enumerate(readings):
            selected = n == 2
            require(read == dict(pid=readings[n % 2]['pid'], namespace=report[mode]['namespace'] if selected else '',
                                 hot=1 if selected else 9, tag=12 if selected else 11), '实际读取未切换或对照漂移')
    else:
        require(report['exit'] != 0 and report['deleted'] == 2 and 0 < report['lease'] <= 60000
                and report['expired'] == -2 and report['checkpoint'].startswith('chk-'), '未触发退出或租约未清')
        require(report['ahead'] == report['restored'] and report['before']['identity'] == report['ahead']['identity']
                and int(report['before']['end'])+1000 == int(report['ahead']['end'])
                and report['hot'] == [1., 2.] and report['categories'] == {'cat': '1', 'other': '1'},
                '检查点恢复与原窗口不符')
        require(report['original'] != report['replacement'] and report['rejected'] is True
                and all(report[k]['end'] > 0 for k in ('retention', 'redis', 'mismatch')), '缺拒绝证明')
    return readings


def run_case(key, root, resources, emit):
    mode = key.split('/')[1]
    owner = label(resources['runId'], key)
    seed = inputs(resources['data']) if mode in ('window', 'oracle') else {}
    emit('ready', dict(mode=mode, target=owner, seed=seed))
    env, java = compile_host(root, resources, ['recsys-streaming', 'recsys-recall'], 'Batch2WindowsHost', owner)
    (root/'catalog.json').write_text(json.dumps(seed.get('categories', {})))
    execute([*java, '-Dapi.version=1.40', 'com.recsys.streaming.reliable.Batch2WindowsHost', mode, str(root),
             resources['data']], root/'host.log', 1100, env)
    evidence = json.loads((root/'read.json').read_text())
    diff = analyse(mode, seed, evidence)
    if mode == 'restore':
        emit('fault', dict(target=owner, fault='checkpoint', effective=evidence['exit'] != 0, lease=evidence['lease']))
    emit('observed', dict(target=owner, report=evidence, diff=diff))
    if mode == 'restore':
        emit('disabled', dict(target=owner, effective=evidence['expired'] != -2))
        emit('recovered', dict(target=owner, healthy=evidence['restored'] == evidence['ahead'],
                               control=evidence['restored']))
    (root/'window-diff.json').write_text(json.dumps(diff))
    if mode == 'window':
        (root/'offsets.json').write_text(json.dumps(dict(source=evidence['source'], next=evidence['next'])))


def verify_case(spec, rows):
    start = rows[0]['data']
    binding = rows[0]['binding']
    mode = start['mode']
    key = '22/'+mode
    require(binding['case'] == mode and start['target'] == label(binding['runId'], key)
            and spec['fault'] == SCENARIOS[key]['fault'], '窗口运行身份不符')
    observation = rows[2 if mode == 'restore' else 1]['data']
    report = observation['report']
    require(observation['target'] == start['target'] and observation['diff'] == analyse(mode, start['seed'], report),
            '窗口复算失败')
    if mode == 'restore':
        require(rows[1]['data']['lease'] == report['lease'] and rows[-1]['data']['control'] == report['restored'],
                '故障与恢复非同一租约窗口')
    return 'PASS', 'WINDOW_'+mode.upper()


class JointHost:
    """独占 JVM 跨站保留 Kafka、Redis 和检查点，数据库身份只经匿名管道逐阶段传入。"""

    def __init__(self, ctx, modules, cls):
        self.root = ctx['root']
        self.owner = label(ctx['runId'], '13/'+ctx['domain'])
        env, java = compile_host(self.root, dict(m2=str(ctx['m2'])), modules, cls.split('.')[-1], self.owner)
        with (self.root/'driver.log').open('xb') as log:
            self.proc = subprocess.Popen([*java, '-Dapi.version=1.40', cls, 'recovery', str(self.root)],
                                         stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=log,
                                         cwd=PROJECT, env=env, start_new_session=True)
        ctx['stack'].callback(self.close)
        self.pending = b''

    def close(self):
        p = self.proc
        if p.stdin.closed:
            return
        try:
            p.stdin.close()
            try:
                p.wait(timeout=45)
            except subprocess.TimeoutExpired:
                os.killpg(p.pid, signal.SIGTERM)
                try:
                    p.wait(timeout=15)
                except subprocess.TimeoutExpired:
                    os.killpg(p.pid, signal.SIGKILL)
                    p.wait(timeout=10)
            require(p.returncode == 0, '联合宿主异常退出')
        finally:
            p.stdout.close()

    def request(self, stage, ctx):
        import select
        import time
        deadline = time.monotonic()+240
        p = self.proc
        p.stdin.write((json.dumps(dict(stage=stage, site=ctx['site'], pg=ctx['pg']))+'\n').encode())
        p.stdin.flush()
        with (self.root/'driver.out').open('ab') as log:
            while True:
                if b'\n' not in self.pending:
                    ready, _, _ = select.select([p.stdout], [], [], max(0, deadline-time.monotonic()))
                    require(ready, '联合宿主超时')
                    part = os.read(p.stdout.fileno(), 65536)
                    require(part, '联合宿主中断')
                    self.pending += part
                    continue
                line, self.pending = self.pending.split(b'\n', 1)
                if line.startswith(b'RX13 '):
                    return json.loads(line[5:])
                log.write(line+b'\n')


def check_joint_pg(ctx,domain):
    """13 的单库域都位于本阶段第零集群。按独占临时目录核对端口，拒绝任意回环库。"""
    pg=ctx.get('pg',{})
    port=pg.get('PGPORT','')
    require(ctx.get('domain')==domain and ctx.get('shards')==[pg] and
            set(pg)=={'PGHOST','PGPORT','PGUSER','PGPASSWORD','PGDATABASE'} and
            pg['PGDATABASE']==domain and pg['PGUSER']=='writer_'+domain and pg['PGPASSWORD'] and
            pg['PGHOST']=='127.0.0.1' and isinstance(port,str) and port.isascii() and port.isdigit()
            and not port.startswith('0') and 1024<int(port)<=65535 and port!='5432'
            and ctx.get('site') in ('old','new','return'),'联合恢复只允许独占单库')
    cluster=ctx['root'].parent.resolve()/(ctx['site']+'-0')
    files=list(cluster.glob('*/db/postmaster.pid'))
    require(len(files)==1 and files[0].resolve()==files[0],'缺少本轮 PG 归属')
    pid=files[0].read_text().splitlines()
    require(len(pid)>=4 and int(pid[0])>0 and Path(pid[1]).resolve()==files[0].parent and pid[3]==port,
            '联合恢复 PG 端口或数据目录不符')


def joint_step(stage, ctx, domain, modules, cls):
    state = ctx.get('state', {})
    if stage == 'cleanup':
        host = state.pop('host', None)
        if host:
            host.close()
        return {}
    check_joint_pg(ctx,domain)
    order = [('seed','old'),('delta','old'),('replay','new'),('read','new'),('replay','return'),('read','return')]
    pos = state.get('pos',0)
    require(pos < len(order) and order[pos] == (stage, ctx['site']), '联合恢复站点或时序失配')
    if stage == 'seed':
        state['host'] = JointHost(ctx, modules, cls)
    actual = state['host'].request(stage, ctx)
    state['pos'] = pos+1
    return actual


def stream_result(stage, ctx, raw, expected):
    """切点与续读均来自独立管理客户端，不能以组的期望位点代替实际进度。"""
    rows = raw['offsets']
    require(sorted(row['partition'] for row in rows) == ['0','1'], '缺分区')
    if stage == 'read':
        require(all(0 <= row['earliest'] <= row['start'] <= row['end'] == row['appliedNext']
                    for row in rows), '恢复位点未追平')
        return dict(restored=[dict(key=ctx['domain'],fields=raw['fields'])], resumed=rows, faults=raw['faults'])
    result = {}
    if stage in ('seed','delta'):
        result['expected'] = [dict(key=ctx['domain'],fields=expected)]
    if stage == 'seed':
        require(raw['fields'] == expected, '切点与业务预期不一致')
        result['offsets'] = rows
    if stage in ('seed','replay'):
        result['refs'] = dict(migration=raw['migration'], configVersion=digest(raw['config']))
    if stage in ('delta','replay'):
        result['watermarks'] = {k:digest([ctx['domain'],k,raw['tombstones']]) for k in ('revocation','deletion')}
    if stage == 'delta':
        result['commits'] = raw['commits']
    return result


def recovery_step(stage,ctx):
    """13 双分区切点以后保留新事件，分别复核两次恢复的窗口和绝对过期时间。"""
    raw = joint_step(stage,ctx,'features',['recsys-streaming','recsys-recall'],
                     'com.recsys.streaming.reliable.Batch2WindowsHost')
    if stage == 'cleanup':
        return {}
    if stage == 'seed':
        ctx['state']['base'] = raw['base']
    end = ctx['state']['base']+(1000 if stage == 'seed' else 2000)
    hot = {'1':2.0} if stage == 'seed' else {'1':2.0,'2':2.0}
    tags = {'cat':'2'} if stage == 'seed' else {'cat':'2','other':'2'}
    result = stream_result(stage,ctx,raw,dict(end=end,hot=hot,tags=tags,expires=[end+86400000]*3))
    if 'refs' in result:
        result['refs']['flinkCheckpoint'] = raw['checkpoint']
    return result
