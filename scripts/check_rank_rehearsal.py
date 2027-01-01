"""隔离 MovieLens 双进程排序演练。先用 Maven package 构建 gateway、rec-engine（保留测试类）。
运行 python3 -B scripts/check_rank_rehearsal.py RELEASE INPUTS_SHA256 BGE NEW_OUTPUT。
需要 PATH 中的 PostgreSQL 16（含 pgvector）、Redis 7、Java 21、Node。
仅接受只读的专属输入副本和可信摘要。仅启动回环进程，退出时删除临时库。
"""
import os
import http.server
import socket
import threading
import tempfile
import signal
import hashlib
import http.client
import json
import math
from pathlib import Path
import secrets
import shutil
import subprocess
import sys
import time
import uuid
from contextlib import ExitStack

ROOT = Path(__file__).resolve().parents[1]
READY = '/api/console/readiness?host=rec-engine&strategy=onnx'
COMMAND = '/api/experiment/commands'
HOST = '127.0.0.1'


def free_port():
    with socket.socket() as sock:
        sock.bind((HOST, 0))
        return sock.getsockname()[1]


def serve_keys(stack):
    class Handler(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            if self.path != '/keys.json':
                return self.send_error(404)
            self.send_response(200)
            self.send_header('Content-Type', 'application/json')
            self.end_headers()
            self.wfile.write(self.server.keys)

    server = http.server.HTTPServer((HOST, 0), Handler)
    stack.callback(server.server_close)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    stack.callback(server.shutdown)
    return server



def require(ok, detail):
    if not ok:
        raise ValueError(detail)


def private_shards(port):
    """分片数据源只读取完整 URL，不从普通的 PG_PORT 推断端口。"""
    require(type(port) is int and 1024 < port <= 65535 and port != 5432, '拒绝默认或非法 PG 端口')
    prefix = f'jdbc:postgresql://{HOST}:{port}/'
    return dict(PG_JDBC_URL=prefix+'rehearsal_ds0', PG_DS1_JDBC_URL=prefix+'rehearsal_ds1')


def run(*cmd):
    return subprocess.check_output(cmd, timeout=150).decode().strip()


def verify(path, pin):
    require(not path.is_symlink() and path.is_file() and not path.stat().st_mode & 0o222, '要求只读文件 '+str(path))
    with path.open('rb') as stream:
        require(hashlib.file_digest(stream, 'sha256').hexdigest() == pin, path)


def validate(root, pin, bge):
    verify(root/'inputs.json', pin)
    m = json.loads((root/'inputs.json').read_bytes())
    require(m['scope'] == 'local48' and m['policy'] == 'v2-rating-only-4-to-5'
            and time.time() < m['checkBefore'], '范围、反馈口径或有效期不符')
    r = m['recall']
    verify(root/'derived.dump', r['derived'])
    verify(root/'dump.rdb', m['redis'])
    verify(root/'recall/manifest.json', r['manifest'])
    for name, digest in r['files'].items():
        verify(root/'recall'/name, digest)
    for name, key in [('model.onnx', 'model'), ('vocab.txt', 'vocabulary')]:
        verify(bge/name, r['contentVectors'][key])
    for name, rank, gen in zip(('previous', 'current'), m['rank'], m['generations'], strict=True):
        for f in rank['files']:
            verify(root/name/f['path'], f['sha256'])
        verify(root/name/'manifest.json', rank['manifest'])
        verify(root/name/'probe.json', rank['probe'])
        sample = json.loads((root/name/'probe.json').read_bytes())
        scores = [e['score'] for e in sample['expected']]
        require(sample['release'] == rank['release'] == gen['release'] and sample['dataset'] == m['dataset']
                and sample['expected'] == rank['expected'] and 2 <= len(scores) <= 32
                and len({e['item'] for e in sample['expected']}) == len(scores)
                and all(0 <= s <= 1 for s in scores) and max(scores)-min(scores) > 2e-5, name)
    return m


def wait(check):
    end = time.monotonic()+120
    while True:
        result = check()
        if result:
            return result
        require(time.monotonic() < end, str(check))
        time.sleep(.5)


def identity(server):
    # 只保存公钥。短期测试签名及私钥均不进入文件或进程参数。
    jwks, token = run('node', '-e', """
const c=require("node:crypto");
const {publicKey,privateKey}=c.generateKeyPairSync("rsa",{modulusLength:2048});
console.log(JSON.stringify({keys:[{...publicKey.export({format:"jwk"}),alg:"RS256",kid:"test"}]}));
const part=o=>Buffer.from(JSON.stringify(o)).toString("base64url");
const body=part({alg:"RS256",kid:"test"})+"."+part({iss:process.argv[1],sub:"reviewer",
    aud:["rehearsal"],owner:"local48",groups:["local48/admins"],exp:Math.floor(Date.now()/1000)+1800});
console.log(body+"."+c.sign("sha256",Buffer.from(body),privateKey).toString("base64url"));
""", f"http://{HOST}:{server.server_port}").splitlines()
    server.keys = jwks.encode()
    return token


class Lab:
    def __init__(self, root, pin, bge, out, cleanup):
        self.root, self.bge, self.out = root, bge, out
        self.m = validate(root, pin, bge)
        out.mkdir(mode=0o700)
        self.cleanup = cleanup
        self.net = 'rank-' + uuid.uuid4().hex[:12]
        self.nodes = {}
        self.common = dict(NACOS_DISCOVERY='false', NACOS_ADDR='127.0.0.1:1',
                           SPRING_CLOUD_NACOS_CONFIG_ENABLED='false',
                           SPRING_CLOUD_NACOS_CONFIG_IMPORT_CHECK_ENABLED='false',
                           MANAGEMENT_TRACING_ENABLED='false', RECSYS_INTERNAL_SECRET=secrets.token_hex(32),
                           RECSYS_SECURITY_ENABLED='true', RECSYS_INTEGRATION_SCOPE='local48',
                           RECSYS_EXPERIMENT_VERSIONS_ENABLED='true')
        server = serve_keys(cleanup)
        self.token = identity(server)
        self.issuer = f'http://{HOST}:{server.server_port}'
        self.work = Path(cleanup.enter_context(tempfile.TemporaryDirectory(dir=out)))
        self.ports = {}
        self.log('inputs', pin=pin, batch=self.net, status=self.m['status'],
                 dataset=self.m['dataset'], vector=self.m['recall']['contentVectors']['version'],
                 recall=self.m['recall']['manifest'], postgres=run('postgres', '--version'),
                 redis=run('redis-server', '--version'))

    def log(self, event, **fields):
        with (self.out/'events.jsonl').open('a') as f:
            print(json.dumps(dict(at=time.time(), event=event, **fields), allow_nan=False), file=f)
        print(event, flush=True)

    def launch(self, name, args, env):
        with (self.out/(name+'.log')).open('ab') as log:
            proc = subprocess.Popen(args, env=env, cwd=self.work, stdin=subprocess.DEVNULL,
                                    stdout=log, stderr=subprocess.STDOUT)
        self.nodes[name] = proc
        self.cleanup.callback(self.remove, name, proc)
        self.log('process', name=name, pid=proc.pid, port=self.ports[name])
        return proc

    def remove(self, name, proc):
        if self.nodes.get(name) != proc:
            return
        if proc.poll() is None:
            proc.send_signal(signal.SIGINT if name == 'db' else signal.SIGTERM)
            try:
                proc.wait(timeout=15)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait()
        del self.nodes[name]
        self.log('stopped', name=name, pid=proc.pid, code=proc.returncode)

    def sql(self, sql):
        return subprocess.check_output(['psql', '-XAtq', '-v', 'ON_ERROR_STOP=1'], env=self.pg,
                                       input=sql.encode(), timeout=120).decode().strip()

    def redis(self, *cmd):
        return subprocess.check_output(['redis-cli', '-h', HOST, '-p', str(self.ports['cache']), '--raw', *cmd],
                                       env=self.rc, timeout=15).decode().strip()

    def prepare(self):
        secret = secrets.token_hex(20)
        data = self.work/'pg'
        password = self.work/'init-password'
        password.write_text(secret)
        base = dict(PATH=os.environ['PATH'], HOME=str(self.work), LC_ALL='C')
        subprocess.run(['initdb', '-D', data, '-E', 'UTF8', '-U', 'postgres', '-A', 'scram-sha-256',
                        '--pwfile='+str(password)], env=base, check=True)
        password.unlink()
        self.ports['db'] = free_port()
        shards = private_shards(self.ports['db'])
        self.pg = dict(base, PGHOST=HOST, PGPORT=str(self.ports['db']), PGUSER='postgres',
                       PGPASSWORD=secret, PGDATABASE='postgres')
        db = self.launch('db', ['postgres', '-D', data, '-h', HOST, '-p', self.pg['PGPORT'],
                                '-c', 'unix_socket_directories=', '-c', 'max_parallel_maintenance_workers=0'], base)
        wait(lambda: db.poll() is None and subprocess.run(['pg_isready'], env=self.pg).returncode == 0)
        self.verify_local_db()
        # 不涉及广告的预演使用空物理库，意外访问业务表时必须失败。
        for name in ('rehearsal_ds0', 'rehearsal_ds1'):
            self.sql('CREATE DATABASE '+name)
        subprocess.run(['pg_restore', '--exit-on-error', '-d', 'postgres', self.root/'derived.dump'],
                       env=self.pg, check=True, timeout=180)
        self.ports['cache'] = free_port()
        self.rc = dict(base, REDISCLI_AUTH=secrets.token_hex(20))
        config = self.work/'redis.conf'
        config.write_text(f"bind {HOST}\nport {self.ports['cache']}\nrequirepass {self.rc['REDISCLI_AUTH']}\n"
                          'save ""\nappendonly no\n')
        shutil.copyfile(self.root/'dump.rdb', self.work/'dump.rdb')
        self.launch('cache', ['redis-server', config], base)
        migration = ROOT/'recsys-rec-engine/src/main/resources/db'
        for p in [ROOT/'recsys-offline/sql/01_schema.sql', *sorted((migration/'experiment-version').glob('*.sql')),
                  *sorted((migration/'rank-evidence').glob('*.sql'))]:
            self.sql(p.read_text())
        reader = secrets.token_hex(20)
        writer = secrets.token_hex(20)
        self.sql(f"""
            ANALYZE; SET enable_nestloop=off;
            INSERT INTO item(item_id,title,category,popularity)
            SELECT m.item_id,m.title,split_part(m.genres,'|',1),count(r.user_id)
            FROM training_v1.published_movie m LEFT JOIN training_v1.published_rating r USING(dataset_id,item_id)
            GROUP BY m.item_id,m.title,m.genres;
            INSERT INTO user_behavior(user_id,item_id,action,value,ts)
            SELECT user_id,item_id,'RATING',rating,to_timestamp(event_seconds) FROM training_v1.published_rating;
            INSERT INTO experiment_membership VALUES('local48',gen_random_uuid(),ARRAY['a','b'],1,9999999999999,30000);
            CREATE ROLE reader LOGIN PASSWORD '{reader}';
            GRANT USAGE ON SCHEMA training_v1 TO reader;
            GRANT SELECT ON ALL TABLES IN SCHEMA training_v1 TO reader;
            CREATE ROLE engine LOGIN PASSWORD '{writer}';
            GRANT SELECT, INSERT, UPDATE ON ALL TABLES IN SCHEMA public TO engine;
            GRANT USAGE ON ALL SEQUENCES IN SCHEMA public TO engine;
        """)
        password = self.work/'reader'
        password.write_text(reader)
        password.chmod(0o400)
        self.common_db = dict(**shards, PG_HOST=HOST, PG_PORT=self.pg['PGPORT'], PG_DB='postgres', PG_USER='engine',
                              PG_PASSWORD=writer, REDIS_HOST=HOST, REDIS_PORT=self.ports['cache'],
                              SPRING_DATA_REDIS_PASSWORD=self.rc['REDISCLI_AUTH'],
                              DERIVED_PG_DB='postgres', DERIVED_PG_USER='reader', DERIVED_PG_PASSWORD_FILE=password)
        require(not self.redis('--scan', '--pattern', 'rt:user:*') and self.redis('EXISTS','recall:rt_hot') == '0',
                '发现实时数据')
        for g in self.m['generations']:
            prefix = 'rec:'+g['release']+':'
            require(self.redis('GET', prefix+'manifest') == g['manifest'], g)
            self.hot = prefix+'recall:hot'
            require(self.hot_ok(), '热榜与独立全量计算不符')
            self.log('features', generation=g, remaining=int(self.redis('TTL', self.hot)))
        require(self.redis('EXISTS', 'rec:local48:active') == '0', '不能依赖可变指针')

    def hot_ok(self):
        rows = self.redis('ZREVRANGE', self.hot, '0', '-1', 'WITHSCORES').splitlines()
        return [[int(i), float(v)] for i, v in zip(rows[::2], rows[1::2], strict=True)] == self.m['reference']['leaderboard']

    def verify_local_db(self):
        db = self.nodes['db']
        folder = self.work/'pg'
        lines = (folder/'postmaster.pid').read_text().splitlines()
        require(db.poll() is None and len(lines) >= 4 and int(lines[0]) == db.pid
                and Path(lines[1]).resolve() == folder.resolve() and int(lines[3]) == self.ports['db']
                and self.pg['PGHOST'] == HOST and self.pg['PGPORT'] == lines[3], '预演 PG 实例归属漂移')

    def app(self, name, env, gateway=False):
        module = 'recsys-gateway' if gateway else 'recsys-rec-engine'
        jar, = (ROOT/module/'target').glob(module+'-*.jar')
        self.ports.setdefault(name, free_port())
        home = self.work/name
        home.mkdir(exist_ok=True)
        args = ['java', '-XX:TieredStopAtLevel=1', '-XX:ActiveProcessorCount=2',
                '-Xmx384m' if gateway else '-Xmx832m', '-Duser.home='+str(home),
                '-Djava.io.tmpdir='+str(home), '-Djava.net.preferIPv4Stack=true']
        if gateway:
            args += ['-jar', jar]
        else:
            args += ['-Dloader.path='+str(self.out/'fixture'), '-cp', jar,
                     'org.springframework.boot.loader.launch.PropertiesLauncher']
        properties = dict(self.common, **env, PATH=os.environ['PATH'], HOME=home, SERVER_ADDRESS=HOST,
                          SERVER_PORT=self.ports[name], SPRING_SECURITY_USER_PASSWORD=secrets.token_hex(25))
        if not gateway:
            self.verify_local_db()
            for key in private_shards(self.ports['db']):
                require(properties.get(key) == self.common_db[key] and
                        properties[key].startswith(f"jdbc:postgresql://{HOST}:{self.ports['db']}/"),
                        '私有分片地址漂移')
        return self.launch(name, args, {key: str(val) for key, val in properties.items()})

    def gateway(self):
        # 固定实例的路由只在隔离网关生效。无标记请求走 Spring Cloud LoadBalancer。
        urls = {i: f'http://{HOST}:{self.ports[i]}' for i in 'ab'}
        routes = [dict(id='pin-'+i, uri=urls[i], predicates=['Header=X-Pin,'+i]) for i in 'ab']
        routes.append(dict(id='balanced', uri='lb://recsys-rec-engine', predicates=['Path=/api/**']))
        config = {'spring.cloud.gateway.routes': routes,
                  'spring.cloud.discovery.client.simple.instances.recsys-rec-engine':
                      [dict(uri=urls[i]) for i in 'ab']}
        self.app('edge', dict(RECSYS_EDGE_CASDOOR='true', CASDOOR_ISSUER=self.issuer,
                 CASDOOR_JWKS=self.issuer+'/keys.json', CASDOOR_ORG='local48',
                 CASDOOR_AUDIENCES='rehearsal', SPRING_APPLICATION_JSON=json.dumps(config)), True)
        self.port = self.ports['edge']

    def engine(self, name, bootstrap=False, member=None, bundle=None):
        m = self.m
        r = m['recall']
        rank = m['rank'][-1]
        generation = rank['release']
        directory = bundle or self.root/'current'
        env = dict(self.common_db, EXPERIMENT_ENABLED='false', RANK_REHEARSAL='true',
                   RECSYS_EXPERIMENT_VERSIONS_INSTANCE=member or name,
                   RECSYS_EXPERIMENT_VERSIONS_BOOTSTRAP=str(bootstrap).lower(),
                   RECSYS_EXPERIMENT_VERSIONS_COMMANDS='true',
                   RECSYS_EXPERIMENT_VERSIONS_MODEL_ADMISSION='true',
                   RECSYS_RANK_PROBE_FILE=directory/'probe.json', RECSYS_RANK_PROBE_SHA256=rank['probe'],
                   RECSYS_RANK_ONNXBUNDLEDIR=directory, RECSYS_RANK_ONNXBUNDLESHA256=rank['manifest'],
                   RECSYS_RANK_EVIDENCE_ENABLED='true', RECSYS_RANK_EVIDENCE_BUILD='rehearsal',
                   RECSYS_FEATURE_RELEASE=generation, RECSYS_FEEDBACK_POLICY='v2',
                   RECSYS_CACHE_SNAPSHOT_NAMESPACE=self.net, RECSYS_RECALL_BUNDLE_ENABLED='true',
                   RECSYS_RECALL_BUNDLE_DIRECTORY=self.root/'recall', RECSYS_RECALL_BUNDLE_SHA256=r['manifest'],
                   RECSYS_VECTORS_ENABLED='true', RECSYS_VECTORS_SCOPE=m['scope'],
                   RECSYS_VECTORS_DATASET=m['dataset'], RECSYS_VECTORS_CUTOFF_SECONDS=m['cutoff'],
                   RECSYS_VECTORS_VERSION=r['contentVectors']['version'], EMBEDDING_PROVIDER='local',
                   BGE_MODEL_PATH=self.bge/'model.onnx', BGE_VOCAB_PATH=self.bge/'vocab.txt',
                   OLD_RELEASE=m['rank'][0]['release'], FAULT_DIR=self.out/'fault')
        self.log('engine', name=name, member=member or name, generation=generation,
                 probe=rank['probe'], manifest=rank['manifest'])
        return self.app(name, env)

    def logs(self, name):
        return (self.out/(name+'.log')).read_text()

    def started(self, name):
        def check():
            text = self.logs(name)
            require(self.nodes[name].poll() is None and 'APPLICATION FAILED' not in text and 'Application run failed' not in text, name)
            return 'Netty started' in text if name == 'edge' else 'REHEARSAL {' in text
        wait(check)

    def decisions(self, name):
        return [json.loads(line.removeprefix('REHEARSAL ')) for line in self.logs(name).splitlines()
                if line.startswith('REHEARSAL {')]

    def probe(self, name):
        d = self.decisions(name)[0]
        expected = self.m['rank'][-1]['expected']
        scores = dict(d['scores'])
        errors = [abs(scores[row['item']]-row['score']) for row in expected]
        require(len(scores) == len(expected) and max(errors) <= 1e-5 and d['served'] == 'onnx'
                and d['artifact'] == self.artifact, d)
        checks = dict(line.split()[1:] for line in self.logs(name).splitlines() if line.startswith('ADMISSION '))
        require(checks == {'control': 'READY', **dict.fromkeys(
            ['scope','old','duplicate','flat','score','digest'], 'INVALID')}, checks)
        self.log('probe', name=name, result=d, errors=errors, checks=checks)

    def request(self, path, pin='a', body=None, status=200, auth=True):
        headers = {'Content-Type': 'application/json'}
        if pin:
            headers['X-Pin'] = pin
        if auth:
            headers['Authorization'] = 'Bearer '+self.token
        conn = http.client.HTTPConnection('127.0.0.1', self.port, timeout=25)
        try:
            conn.request('POST' if body else 'GET', path, json.dumps(body) if body else None, headers)
            response = conn.getresponse()
            raw = response.read()
            require(response.status == status, (path, response.status, raw[:500]))
            member = response.getheader('X-Rehearsal-Instance')
            if status != 200:
                self.log('refused', path=path, status=status, command=body)
                return
            require(member in ('a', 'b') and (not pin or member == pin), member)
            return member, json.loads(raw)
        finally:
            conn.close()

    def ready(self, name='a'):
        return self.request(READY, name)[1]

    def command(self, version, target=None, denied=False):
        def layer(name, variants):
            return dict(layer=name, weights=[dict(variant=v, value=i*100) for i, v in enumerate(variants)])
        body = dict(commandId=str(uuid.uuid4()), expectedVersion=version)
        if target:
            body.update(action='ROLLBACK', targetVersion=target)
        else:
            body.update(action='APPLY', changes=dict(enabled=True, layers=[
                layer('rank', ['v1', 'onnx']), layer('recall', ['base', 'plus'])]))
        reply = self.request(COMMAND, body=body, status=409 if denied else 200)
        receipt = self.request(COMMAND+'/'+body['commandId'])[1]
        self.log('command', body=body, receipt=receipt)
        require(receipt['state'] == ('REJECTED' if denied else 'COMPLETED'), receipt)
        require(receipt['version'] == version if denied else receipt == reply[1] and receipt['version'] != version, receipt)
        return receipt['version']

    def start(self):
        self.artifact = json.loads((self.root/'current/probe.json').read_bytes())['artifact']
        (self.out/'fault').mkdir()
        path = Path('com/recsys/recengine/experiment')
        dest = self.out/'fixture'/path
        dest.mkdir(parents=True)
        for source in (ROOT/'recsys-rec-engine/target/test-classes'/path).glob('RankRehearsal*.class'):
            shutil.copyfile(source, dest/source.name)
        require((dest/'RankRehearsal.class').exists(), '测试夹具未编译')
        self.ports.update(a=free_port(), b=free_port())
        require(len(set(self.ports.values())) == len(self.ports), '端口冲突')
        self.gateway()
        self.engine('a', True)
        self.started('edge')
        self.started('a')
        self.probe('a')
        self.sql("UPDATE experiment_head SET writable=true WHERE scope='local48'")
        self.initial = self.sql("SELECT version FROM experiment_head")
        self.request(READY, auth=False, status=401)
        state = self.ready()
        self.log('missing', state=state)
        require([m['reason'] for m in state['members']] == ['READY', 'MISSING'], state)
        self.command(self.initial, denied=True)
        self.engine('b')
        self.started('b')
        self.probe('b')
        self.log('pair', state=self.ready())
        require(self.nodes['a'].pid != self.nodes['b'].pid, '未隔离引擎')

    def metrics(self, name):
        conn = http.client.HTTPConnection(HOST, self.ports[name], timeout=10)
        try:
            conn.request('GET', '/actuator/prometheus')
            response = conn.getresponse()
            require(response.status == 200, response.status)
            rows = response.read().decode().splitlines()
            return [r for r in rows if r.startswith(('recsys_rank_total', 'recsys_recommend_cache_total',
                        'recsys_recommend_duration_seconds_count',
                        'recsys_recommend_empty_total', 'recsys_recall_channel_total', 'recsys_exposure_total'))]
        finally:
            conn.close()

    def snapshot(self, stage, version):
        def aligned():
            state = self.ready()
            if state['complete'] and all(x['version'] == version for x in state['members']):
                return state
        wait(aligned)
        states = [self.ready(n) for n in 'ab']
        boots = self.sql("""SELECT DISTINCT ON(instance) instance,boot FROM experiment_rank_probe
                            ORDER BY instance,observed_ms DESC""").splitlines()
        self.boots = dict(row.split('|') for row in boots)
        require(set(self.boots) == {'a','b'} and len(set(self.boots.values())) == 2, self.boots)
        self.log(stage, states=states, boots=self.boots, raw={n: self.metrics(n) for n in 'ab'})
        counters = {}
        for name, state in zip('ab', states):
            x = state['execution']
            rank = self.m['rank'][-1]
            require(state['complete'] and state['expected'] == state['ready'] == 2 and x['instance'] == name
                    and all(m['version'] == version and m['probe'] == rank['probe'] for m in state['members'])
                    and x['rankSha'] == self.artifact and x['featureRelease'] == rank['release'], state)
            counters[name] = (x['requested'], x['adopted'])
        return counters

    def pages(self, stage, version, requests, served='onnx', reason='ok', requested='onnx'):
        before = self.snapshot(stage+'-before', version)
        offsets = {n: len(self.decisions(n)) for n in 'ab'}
        pages = []
        for pin, user in requests:
            name, page = self.request('/api/recommend?size=3&userId='+str(user), pin, auth=False)
            require(page['traceId'] and page['traceId'] not in self.traces and not page.get('explain')
                    and page['userId'] == user and len(page['items']) == 3, page)
            self.traces.add(page['traceId'])
            pages.append((name, page))
        def deliveries():
            rows = self.sql("""SELECT row_to_json(t) FROM (
                SELECT exposure_id,user_id,item_id,position,bucket,experiment_version,requested,served,reason,artifact
                FROM user_behavior JOIN rank_delivery_evidence USING(exposure_id)
                WHERE action='IMPRESSION' AND scene='feed') t""")
            return [json.loads(row) for row in rows.splitlines()] if len(rows.splitlines()) >= len(self.ids)+3*len(pages) else None
        evidence = wait(deliveries)
        require(len(evidence) == len(self.ids)+3*len(pages), len(evidence))
        by_id = {row['exposure_id']: row for row in evidence}
        after = self.snapshot(stage+'-after', version)
        for n in 'ab':
            group = [p for name, p in pages if name == n]
            decisions = self.decisions(n)[offsets[n]:]
            require(len(group) == len(decisions), (stage, n, len(group), len(decisions)))
            if all(pin is None for pin, user in requests):
                require(len(group) == len(pages)//2, '负载均衡不符 '+n)
            require(after[n] == (before[n][0]+len(group)*(requested == 'onnx'),
                                 before[n][1]+len(group)*(served == 'onnx')), (before, after))
            for page, d in zip(group, decisions):
                rows = []
                require(d['user'] == page['userId'] and d['requested'] == requested
                        and d['served'] == served and d['reason'] == reason, d)
                require(len({item['itemId'] for item in page['items']}) == 3, page)
                for pos, item in enumerate(page['items'], 1):
                    exposure = item['exposureId']
                    require(math.isfinite(item['score']) and exposure and exposure not in self.ids, exposure)
                    self.ids.add(exposure)
                    row = by_id[exposure]
                    require(row['user_id'] == page['userId'] and row['position'] == pos
                            and row['item_id'] == item['itemId'] and item['itemId'] in dict(d['scores'])
                            and row['experiment_version'] == version and 'rank:'+requested in row['bucket'].split(';')
                            and row['artifact'] == d['artifact'] == (self.artifact if served == 'onnx' else 'rehearsal')
                            and all(row[key] == d[key] for key in ('served','requested','reason')), row)
                    rows.append(row)
                self.log('request', stage=stage, member=n, boot=self.boots[n], page=page,
                         generation=self.m['rank'][-1]['release'], decision=d, delivery=rows)

    def exercise(self):
        self.ids, self.traces = set(), set()
        self.pages('baseline', self.initial, [('a', 7), ('b', 10)], 'rule', requested='v1')
        fault = self.out/'fault'
        (fault/'revoked').touch()
        self.request(READY, status=403)
        (fault/'revoked').unlink()
        version = self.command(self.initial)
        for n, first in [('a', 1), ('b', 11)]:
            self.pages('normal-'+n, version, [(n, i) for i in range(first, first+10)])
        self.pages('balanced', version, [(None, i) for i in range(21,25)])
        for marker, reason in [('empty-model','empty'), ('unavailable','not_ready')]:
            (fault/marker).touch()
            try:
                self.pages(marker, version, [('a', 7), ('b', 10)], 'rule', reason)
            finally:
                (fault/marker).unlink()
        before = self.snapshot('empty-before', version)
        (fault/'empty-recall').touch()
        for n in 'ab':
            _, page = self.request('/api/recommend?size=3&userId=7', n, auth=False)
            require(not page['items'], page)
            self.log('empty-recall', member=n, page=page)
        (fault/'empty-recall').unlink()
        require(before == self.snapshot('empty-after', version), '空召回计数变化')
        self.cache(version, 'onnx')
        back = self.command(version, self.initial)
        self.pages('rollback', back, [('a',7), ('b',10)], 'rule', requested='v1')
        self.cache(back, 'rule')
        self.faults(back, version)

    def cache(self, version, strategy):
        # 取证开关会主动旁路缓存。仅对缓存组在夹具中关闭该开关，保留真实 ServingWindow。
        marker = self.out/'fault/cache'
        marker.touch()
        try:
            pages = []
            before = self.snapshot('cache-start', version)
            n = len(self.decisions('a'))
            def hits():
                return sum(float(row.split()[-1]) for row in self.metrics('a')
                           if row.startswith('recsys_recommend_cache_total{') and 'result="hit"' in row)
            previous = hits()
            for i in range(2):
                _, page = self.request('/api/recommend?size=3&userId=7', 'a', auth=False)
                pages.append(page)
                require(len(page['items']) == 3 and len(self.decisions('a')) == n+1, page)
                current = self.ready()['execution']
                require((current['requested'], current['adopted']) == tuple(
                    value+(strategy == 'onnx') for value in before['a']), current)
            require(self.decisions('a')[-1]['served'] == strategy, strategy)
            require([i['itemId'] for i in pages[0]['items']] == [i['itemId'] for i in pages[1]['items']]
                    and len({i['exposureId'] for p in pages for i in p['items']}) == 6, pages)
            keys = self.redis('--scan', '--pattern', 'cache:recommend:v3:*')
            require(keys and hits() == previous+1, '快照缓存未命中')
            self.log('cache-hit', version=version, strategy=strategy, pages=pages, keys=keys, after=current)
        finally:
            marker.unlink()

    def faults(self, back, version):
        # 保留活动指针为空。只在本次内存副本变更热门成员，独立全量核对后恢复。
        first, score = self.m['reference']['leaderboard'][0]
        self.redis('ZREM', self.hot, str(first))
        self.redis('ZADD', self.hot, str(score), '9999999')
        require(int(self.redis('ZCARD', self.hot)) == self.m['reference']['hot'], '无效篡改')
        require(not self.hot_ok(), '同数量篡改漏检')
        self.redis('ZREM', self.hot, '9999999')
        self.redis('ZADD', self.hot, str(score), str(first))
        require(self.hot_ok(), '热门榜未恢复')
        self.log('hot-restored', count=self.m['reference']['hot'])

        def rejected(reason):
            state = self.ready()
            self.log(reason, state=state)
            require(not state['complete'] and reason in [m['reason'] for m in state['members']], state)
            self.command(back, version, denied=True)

        # 暂停独立 JVM，不改写数据库历史。旧实例复活后必须重新提供有效证明。
        self.nodes['b'].send_signal(signal.SIGSTOP)
        try:
            time.sleep(16)
            rejected('STALE')
        finally:
            self.nodes['b'].send_signal(signal.SIGCONT)
        self.snapshot('resumed', back)
        # 同名的新进程使用单独破坏的模型副本。原有两个进程和部署文件保持只读。
        damaged = self.work/'damaged'
        shutil.copytree(self.root/'current', damaged)
        model = damaged/'model/model.onnx'
        model.chmod(0o600)
        model.write_bytes(b'invalid')
        model.chmod(0o400)
        self.engine('duplicate', member='b', bundle=damaged)
        self.started('duplicate')
        result = self.decisions('duplicate')[0]
        require(result['served'] == 'rule' and result['reason'] == 'not_ready', result)
        processes = self.sql("SELECT DISTINCT instance,boot,status,version FROM experiment_rank_probe ORDER BY 1,2")
        self.log('corrupt-model', decision=result, observations=processes)
        require('INVALID' in processes, processes)
        rejected('DUPLICATE_BOOT')
        self.remove('duplicate', self.nodes['duplicate'])
        for folder in (damaged, damaged/'model'):
            folder.chmod(0o700)
        self.snapshot('single-boot', back)
        self.pages('restored', back, [('a',7), ('b',10)], 'rule', requested='v1')
        require(self.redis('EXISTS','rec:local48:active') == '0', '不允许切换活动指针')
        self.log('history', versions=self.sql('SELECT version,parent,rollback_from FROM experiment_version ORDER BY revision'),
                 bindings=self.sql('SELECT version,probe,artifact FROM experiment_rank_binding'))


def main():
    _, root, pin, bge, out = sys.argv
    with ExitStack() as stack:
        lab = Lab(Path(root).resolve(), pin, Path(bge).resolve(), Path(out).resolve(), stack)
        lab.prepare()
        lab.start()
        lab.exercise()
        validate(lab.root, pin, lab.bge)
    lab.log('complete', batch=lab.net, delivered=len(lab.ids))


if __name__ == '__main__':
    main()
