"""本人独占实链。身份、用户偏好、可见、点击、投影和交付必须逐号连通。"""
from contextlib import ExitStack
from hashlib import sha256
from pathlib import Path
import json
import os
import secrets
import subprocess
import tempfile
import time
import uuid

import batch2_identity as identity
import check_rank_rehearsal as live
from batch2_windows import compile_host, execute, label, require, PROJECT

SCENARIOS = {
    '15/visible-click': dict(requires=[], fault=None),
    '15/recover-receipt': dict(requires=['15/visible-click'], fault='receipt-loss'),
    '15/restart': dict(requires=['15/visible-click'], fault='process-exit'),
    '15/read-path': dict(requires=['15/visible-click'], fault='pause-seen'),
    '35/device': dict(requires=[], fault=None),
    '35/gain': dict(requires=[], fault=None),
    '35/close': dict(requires=[], fault='revoke'),
}
PIN = 'cd5c37cb0d73c783517b47f9ca5d7cf3b8767a7e8b6e3bb39cbc578f7c12bc6a'
MODULES = ['recsys-rec-engine', 'recsys-user-service', 'recsys-content-service', 'recsys-behavior', 'recsys-gateway']
TOPIC = 'behavior-accepted-v1.me-ISOLATED-local48'
VISIBLE = 'personal-visible-v1.me-ISOLATED-local48'


def rescore(score, category, points, now):
    require(len(points) <= 20 and len({p['item'] for p in points}) == len(points), '会话物品重复或超限')
    weights = []
    for p in points:
        if p['at'] <= now and p['category']:
            require(min(p['dwell'], p['play']) >= 0, '时长无效')
            weight = int(p['click'])+min(1, p['dwell']/15000)+min(1, p['play']/30000)
            weights.append((p['category'], weight*2**((p['at']-now)/120000)))
    total = max(3, sum(w for _, w in weights))
    return score+abs(score)*min(.15, .15*sum(w for c, w in weights if c == category)/total)


def remaining_case(resources, rows):
    b = rows[0]['binding']
    key = b['item']+'/'+b['case']
    owner = label(resources['runId'], key)
    pending = identity.remaining(identity.run, [identity.owner(resources['runId'], key, 'orgalpha')],
                                 [v for row in rows for v in row['data'].get('volumes', [])])
    for marker in (owner, 'rx14-'+identity.owner(resources['runId'], key, 'orgalpha')+'-'):
        found = subprocess.run(['pgrep', '-f', marker], text=True, capture_output=True, timeout=5)
        require(found.returncode in (0, 1), '进程复核失败')
        pending += found.stdout.splitlines()
    return pending


def install(sql, module, folder, upto=None):
    for path in sorted((PROJECT/module/'src/main/resources/db'/folder).glob('V*.sql'))[:upto]:
        raw = path.read_bytes()
        sql("SET recsys.migration_sha256='"+sha256(raw).hexdigest()+"';\n"+raw.decode())


def coordinator_ready(container,group):
    # 首次查询触发 __consumer_offsets 创建。只有明确返回本轮组不存在才可交给 Seen 初始化。
    status = identity.run('docker','exec',container,'/opt/kafka/bin/kafka-consumer-groups.sh',
                          '--bootstrap-server','localhost:9092','--describe','--group',group,
                          '--state','--timeout','10000',timeout=20)
    return status == "Error: Consumer group '"+group+"' does not exist."


def broker(app,group):
    port = identity.port()
    target = '127.0.0.1:'+str(port)
    env = dict(KAFKA_NODE_ID='1', KAFKA_PROCESS_ROLES='broker,controller',
               KAFKA_CONTROLLER_QUORUM_VOTERS='1@localhost:9093', KAFKA_CONTROLLER_LISTENER_NAMES='CONTROLLER',
               KAFKA_INTER_BROKER_LISTENER_NAME='INTERNAL', KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR='1',
               KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS='0', KAFKA_AUTO_CREATE_TOPICS_ENABLE='false',
               KAFKA_LISTENERS='INTERNAL://0.0.0.0:9092,CONTROLLER://0.0.0.0:9093,HOST://0.0.0.0:19092',
               KAFKA_ADVERTISED_LISTENERS='INTERNAL://localhost:9092,HOST://'+target,
               KAFKA_LISTENER_SECURITY_PROTOCOL_MAP='INTERNAL:PLAINTEXT,CONTROLLER:PLAINTEXT,HOST:PLAINTEXT')
    app.kafka = app.container('-p', target+':19092', *[v for k in env for v in ('-e',k)], 'apache/kafka:3.7.1',
                              env=dict(os.environ, **env))
    identity.wait(lambda: 'Kafka Server started' in identity.run('docker','logs',app.kafka), 'broker')
    for topic in (TOPIC, VISIBLE):
        identity.run('docker','exec',app.kafka,'/opt/kafka/bin/kafka-topics.sh','--bootstrap-server','localhost:9092',
                     '--create','--topic',topic,'--partitions','1','--replication-factor','1','--config','cleanup.policy=delete',
                     '--config','max.message.bytes=1048576')
    identity.wait(lambda: coordinator_ready(app.kafka,group), 'Kafka group coordinator')
    return target


def private_databases(port):
    """ShardingSphere 不解析 PG_PORT，两个完整 URL 都要显式指向本轮分片。"""
    require(type(port) is int and 1024<port<=65535 and port!=5432,'不允许默认库端口')
    base=f'jdbc:postgresql://127.0.0.1:{port}/'
    return dict(PG_HOST='127.0.0.1',PG_PORT=str(port),PG_DB='postgres',PG_USER='engine',
                AD_PG_DB='postgres',DERIVED_PG_DB='postgres',USER_PG_DB='postgres',CONTENT_PG_DB='postgres',
                BEHAVIOR_PG_DB='events',PG_JDBC_URL=base+'rx15_ds0',PG_DS1_JDBC_URL=base+'rx15_ds1')


def check_databases(env,port):
    expected=private_databases(port)
    require(all(env.get(k)==v for k,v in expected.items()) and env.get('PG_PASSWORD'),'私有数据库绑定不完整')
    require(not any(k.startswith(('SPRING_DATASOURCE','SPRING_APPLICATION_JSON','SPRING_CONFIG_',
                                  'JAVA_TOOL_OPTIONS','JDK_JAVA_OPTIONS','_JAVA_OPTIONS'))
                    or k.endswith('JDBC_URL') and k not in expected for k in env),'数据库配置存在外部覆盖')


class Personal(live.Lab):
    """只复用 20 的固定数据和正式引擎启动参数。身份始终由本次新 Casdoor 签发。"""
    def __init__(self, resources, root, owner, stack, app):
        self.root, self.bge = Path(resources['release']), Path(resources['bge'])
        self.m = live.validate(self.root, PIN, self.bge)
        self.out = root/owner
        self.out.mkdir(mode=0o700)
        self.cleanup, self.net, self.nodes, self.ports, self.login = stack, owner, {}, {}, app
        self.work = Path(stack.enter_context(tempfile.TemporaryDirectory(dir=self.out)))
        self.common = dict(NACOS_DISCOVERY='false', NACOS_ADDR='127.0.0.1:1',
                           SPRING_CLOUD_NACOS_CONFIG_ENABLED='false', SPRING_CLOUD_NACOS_CONFIG_IMPORT_CHECK_ENABLED='false',
                           MANAGEMENT_TRACING_ENABLED='false', RECSYS_INTERNAL_SECRET=app.token_key,
                           RECSYS_SECURITY_ENABLED='true', RECSYS_INTEGRATION_SCOPE='local48',
                           RECSYS_PERSONAL_ENABLED='true', RECSYS_PERSONAL_VERIFIED='false')
        self.group = 'personal-'+owner

    def check_pg(self):
        port=self.ports['db']
        private_databases(port)
        require(self.pg['PGHOST']=='127.0.0.1' and self.pg['PGPORT']==str(port)
                and self.pg['PGDATABASE']=='postgres','私有 PG 环境漂移')

    def check_owner(self):
        self.check_pg()
        db=self.nodes['db']
        lines=(self.work/'pg/postmaster.pid').read_text().splitlines()
        require(db.poll() is None and len(lines)>=4 and int(lines[0])==db.pid and
                Path(lines[1]).resolve()==(self.work/'pg').resolve() and int(lines[3])==self.ports['db'],
                'PG 进程、目录或端口归属不符')

    def launch(self,name,args,env):
        """所有重启也走此检查。先核对实际服务环境，禁止回落到共享开发栈。"""
        if name=='db':
            self.check_pg()
            require(args[args.index('-h')+1]=='127.0.0.1' and args[args.index('-p')+1]==self.pg['PGPORT']
                    and args[args.index('-D')+1]==self.work/'pg','PG 启动参数不符')
        elif name in ('a','behavior','user','content'):
            check_databases(env,self.ports['db'])
            self.check_owner()
        else:
            require(name in ('edge','cache') and not any(k.startswith(('PG_','SPRING_DATASOURCE'))
                    or k.endswith('JDBC_URL') for k in env),'未登记宿主或非数据库服务含连接配置')
        return super().launch(name,args,env)

    def sql(self,sql):
        self.check_owner()
        return super().sql(sql)

    def private_shards(self):
        # 复用离线库的四表定义，去掉建库与切库元命令。仅授予元数据探测需要的只读权限。
        raw=(PROJECT/'recsys-offline/sql/04b_ds1_bootstrap.sql').read_text()
        ddl=raw[raw.index('CREATE TABLE IF NOT EXISTS advertiser ('):]
        require('\\' not in ddl and 'CREATE DATABASE' not in ddl,'物理分片定义包含连接命令')
        for db in ('rx15_ds0','rx15_ds1'):
            self.sql('CREATE DATABASE '+db)
            self.check_owner()
            result=subprocess.run(['psql','-XAtq','-v','ON_ERROR_STOP=1'],env=dict(self.pg,PGDATABASE=db),
                                  input=ddl+'\nGRANT SELECT ON ALL TABLES IN SCHEMA public TO engine;\n'
                                  'SELECT current_database(),inet_server_port();',text=True,capture_output=True,
                                  timeout=60,check=True)
            require(result.stdout.strip()==db+'|'+self.pg['PGPORT'],'物理分片归属不符')
        self.common_db.update(private_databases(self.ports['db']))
        check_databases(self.common_db,self.ports['db'])

    def behavior(self, sql):
        self.check_owner()
        return subprocess.check_output(['psql', '-XAtq', '-v', 'ON_ERROR_STOP=1'],
                                       env=dict(self.pg, PGDATABASE='events'), input=sql.encode(),timeout=60).decode().strip()

    def prepare(self):
        super().prepare()
        self.private_shards()
        self.sql('CREATE DATABASE events')
        schema = (PROJECT/'recsys-offline/sql/01_schema.sql').read_text()
        self.behavior(schema[schema.index('CREATE TABLE IF NOT EXISTS user_behavior'):])
        install(self.behavior, 'recsys-behavior', 'behavior-events')
        install(self.behavior, 'recsys-behavior', 'personal-receipt', 1)
        install(self.sql, 'recsys-user', 'preferences')
        install(self.sql, 'recsys-rec-engine', 'personal-delivery', 1)
        install(self.sql, 'recsys-rec-engine', 'engine-seen')
        app = self.login

        def ref(kind, value):
            return sha256(f'personal-v1\n{kind}\nlocal48\n{app.url}\n{app.organization}\n{value}'.encode()).hexdigest()

        source, subject = ref('client',app.client), ref('subject',app.subject)
        self.sql(f"""
        UPDATE experiment_membership SET members=ARRAY['a'],max_gap_ms=15000 WHERE scope='local48';
        INSERT INTO app_user(user_id,profile) VALUES(7,'{{"categories":["Comedy","Action"]}}')
            ON CONFLICT(user_id) DO UPDATE SET profile=EXCLUDED.profile;
        INSERT INTO preferences_v1.preference_head(scope,subject,source,user_id,approval,enabled,measure,valid_until,
            soft_ttl_seconds,block_ttl_seconds,soft_permille,sessions)
        VALUES('local48','{subject}','{source}',7,'ISOLATED',true,true,now()+interval '1 hour',60,0,500,true);
        INSERT INTO personal_delivery_v1.policy(scope,source,version,traffic,approval,ratio,duration_ms,ttl_ms,active)
        VALUES('local48','{source}','natural-text-v1','ISOLATED','ISOLATED',5000,1000,300000,true);
        INSERT INTO personal_delivery_v1.content_grant SELECT 'local48','{source}',item_id,'ISOLATED',
            now()+interval '1 hour',true FROM item;
        GRANT USAGE ON SCHEMA personal_delivery_v1,preferences_v1 TO engine;
        GRANT SELECT,INSERT,UPDATE,DELETE ON ALL TABLES IN SCHEMA personal_delivery_v1,preferences_v1 TO engine;
        GRANT SELECT,INSERT,UPDATE,DELETE ON ALL TABLES IN SCHEMA public TO engine;
        GRANT USAGE ON ALL SEQUENCES IN SCHEMA public,personal_delivery_v1,preferences_v1 TO engine;
        """)
        self.behavior("""
        GRANT SELECT,INSERT,UPDATE,DELETE ON ALL TABLES IN SCHEMA public,personal_receipt_v1 TO engine;
        GRANT USAGE ON SCHEMA personal_receipt_v1 TO engine;
        GRANT USAGE ON ALL SEQUENCES IN SCHEMA public,personal_receipt_v1 TO engine;
        """)
        self.common.update(KAFKA_SERVERS=broker(app,self.group))
        self.ports.update({k:identity.port() for k in ('a','edge','user','content','behavior','ugrpc','cgrpc')})
        require(len(set(self.ports.values()))==len(self.ports),'端口冲突')

    def app(self, name, env, gateway=False):
        if name == 'a':
            # 本人偏好 RPC 在用户服务核对引擎主体。默认 recsys 只适用于非本人兼容路径。
            # 隔离实例首次建连和加载目录也计入等待时间。沿用本机部署的有界预算，
            # 不重发请求，保留交付、资格、时序和故障恢复的原始断言。
            env.update(RECSYS_SECURITY_SERVICENAME='recsys-rec-engine',
                       GRPC_DEADLINE_MS='3000',
                       RECSYS_RECALL_PARALLEL_TIMEOUTMS='1500',
                       RECSYS_RECALL_PARALLEL_TOTALTIMEOUTMS='1500',
                       RECSYS_RECALL_PARALLEL_PREFETCHTIMEOUTMS='300',
                       RECSYS_RECALL_CACHEBUDGET_REDISWAITMS='350',
                       RECSYS_RECALL_CACHEBUDGET_DATABASEWAITMS='650',
                       RECSYS_EXPERIMENT_VERSIONS_ENABLED='true', RECSYS_EXPERIMENT_VERSIONS_COMMANDS='false',
                       RANK_REHEARSAL='false', RECSYS_PERSONAL_ADMISSION='true', SEEN_SOURCE='replica',
                       USER_SERVING_MODE='grpc', CONTENT_SERVING_MODE='grpc', SEEN_LIVE_TOPIC=TOPIC,
                       SEEN_LIVE_GROUP=self.group, RECSYS_BEHAVIOR_SEEN_RECOVERY_ENABLED='true',
                       USER_GRPC='static://127.0.0.1:'+str(self.ports['ugrpc']),
                       CONTENT_GRPC='static://127.0.0.1:'+str(self.ports['cgrpc']), RX_CONTROL=self.out)
        return super().app(name, env, gateway)

    def service(self, name):
        module = 'recsys-'+name+('-service' if name != 'behavior' else '')
        jar, = (PROJECT/module/'target').glob(module+'-*.jar')
        env = dict(self.common, **self.common_db, PATH=os.environ['PATH'], HOME=self.work, SERVER_ADDRESS='127.0.0.1',
                   SERVER_PORT=self.ports[name], SPRING_SECURITY_USER_PASSWORD=secrets.token_hex(20))
        if name == 'behavior':
            env.update(BEHAVIOR_PG_DB='events', RECSYS_BEHAVIOR_EVENTS_CAPTURE_ENABLED='true',
                       RECSYS_BEHAVIOR_EVENTS_RELAY_ENABLED='true', RECSYS_BEHAVIOR_EVENTS_TOPIC=TOPIC,
                       RECSYS_PERSONAL_ENGINE_URL=identity.url(self.ports['a']), RECSYS_PERSONAL_RECEIPTS='true',
                       RECSYS_PERSONAL_RELAY='true')
        else:
            env.update(GRPC_SERVER_ADDRESS='127.0.0.1', GRPC_SERVER_PORT=self.ports[name[0]+'grpc'])
        return self.launch(name, ['java','-XX:ActiveProcessorCount=2','-XX:TieredStopAtLevel=1','-Xmx384m',
                                  '-Duser.home='+str(self.work),*(['-jar',jar] if name=='behavior' else
                                  ['-Dloader.path='+str(self.out/'fixture'),'-cp',jar,
                                   'org.springframework.boot.loader.launch.PropertiesLauncher'])], {k:str(v) for k,v in env.items()})

    def healthy(self, name):
        def ready():
            require(self.nodes[name].poll() is None, name+' 启动失败')
            try:
                return identity.local(identity.url(self.ports[name])+'/actuator/health')['status']=='UP'
            except OSError:
                return False
        live.wait(ready)

    def seen(self):
        path = self.out/'seen.json'
        return json.loads(path.read_bytes()) if path.is_file() else {}

    def boot(self):
        for name in ('user','content','behavior'):
            self.service(name)
        for name in ('user','content','behavior'):
            self.healthy(name)
        self.engine('a',True)
        self.healthy('a')
        live.wait(lambda:self.seen().get('assigned'))
        app=self.login
        self.app('edge',dict(RECSYS_EDGE_CASDOOR='true',CASDOOR_ISSUER=app.url,
                 CASDOOR_JWKS=identity.local(app.url+'/.well-known/openid-configuration')['jwks_uri'],
                 CASDOOR_ORG=app.organization,CASDOOR_AUDIENCES=app.client,RECSYS_PERSONAL_CLIENT_ID=app.client,
                 SPRING_PROFILES_ACTIVE='static', REC_ENGINE_PORT=self.ports['a'], BEHAVIOR_PORT=self.ports['behavior'],
                 CONSOLE_PORT=self.ports['a'], ADVERTISER_PORT=self.ports['a']), True)
        self.started('edge')


def build(root, resources, owner):
    fixture = root/owner/'fixture'
    fixture.mkdir()
    env,_ = compile_host(fixture, resources, MODULES, 'Batch2PersonalHost', owner)
    execute(['mvn','-o','-B','-Dmaven.repo.local='+resources['m2'],'-DskipTests',
             '-Drecsys.owner='+owner,'-pl',','.join(MODULES),'-am','package'], root/'package.log',420,env)
    return env


def browser(app, lab, env):
    project = PROJECT/'console'
    vite = project/'node_modules/.bin/vite'
    identity.run(str(vite),'build',str(project),'--outDir',str(app.directory/'dist'),'--emptyOutDir',timeout=150,
                 env=dict(env,VITE_AUTH_MODE='oidc',VITE_CASDOOR_ISSUER=app.url,
                          VITE_CASDOOR_ORGANIZATION=app.organization,VITE_CASDOOR_CLIENT_ID=app.client,
                          VITE_CONSOLE_FEATURES='personal'))
    identity.launch(app,'preview',[vite,'preview','--outDir',str(app.directory/'dist'),'--host','127.0.0.1',
                    '--port',app.callback.rsplit(':',1)[1],'--strictPort'],
                    dict(env,RECSYS_GATEWAY=identity.url(lab.ports['edge'])),project)
    identity.wait(lambda:identity.direct(app.callback)['code']==401,'preview')
    return identity.launch(app,'personal',['node',PROJECT/'scripts/test_batch2_personal.cjs',lab.net],env,pipe=True)


def login(proc, app, other=False):
    return identity.rpc(proc,kind='login',issuer=app.url,site=app.callback,org=app.organization,client=app.client,
                        role=app.unbound if other else app.username,password=app.unbound_password if other else app.password,
                        subject=identity.sql(app,f"""SELECT id FROM "user" WHERE owner='{app.organization}'
                                            AND name='unbound'""",True) if other else app.subject)


def records(query, sql):
    return [json.loads(s) for s in sql('SELECT row_to_json(t) FROM ('+query+') t').splitlines()]


def rpc_evidence(lab):
    return {name:[json.loads(line.removeprefix('PERSONAL_RPC ')) for line in lab.logs(name).splitlines()
                  if line.startswith('PERSONAL_RPC ')] for name in ('a','user','content')}


def facts(lab):
    return dict(delivery=records("""
        SELECT d.operation_id,d.delivery_id,d.user_id,d.scope,d.scene,d.experiment_version,d.issued_ms,d.expires_ms,
               d.requested,d.served,d.reason,d.artifact,d.bucket,d.slots,d.policy_version,d.state,
               floor(extract(epoch FROM d.created_at)*1000)::bigint AS created,
               s.item_id,s.exposure_id,s.receipt_ref,s.position,s.category,s.content_sha
        FROM personal_delivery_v1.delivery d JOIN personal_delivery_v1.delivery_snapshot s USING(delivery_id,scope)
        ORDER BY d.created_at,s.position""",lab.sql),
        receipt=records("""
        SELECT e.operation_id,e.delivery_id,e.item_id,e.user_id,e.exposure_id,e.receipt_ref,e.traffic,e.position,
               e.experiment_version,e.scope,e.scene,e.bucket,f.kind,f.event_id,f.observed_ms,f.accepted_ms,f.receipt_id,
               c.command_id,c.ratio,c.duration_ms,c.visible,c.focused,c.rejection,f.behavior_id,
               o.status,o.wire_payload_sha256,o.attempts,b.action,b.exposure_id AS attributed,v.state AS visible_state
        FROM personal_receipt_v1.exposure e JOIN personal_receipt_v1.fact f USING(scope,exposure_id)
        JOIN personal_receipt_v1.command c USING(scope,exposure_id,receipt_id)
        LEFT JOIN behavior_event_outbox o ON o.event_id=f.event_id
        LEFT JOIN user_behavior b ON b.id=f.behavior_id
        LEFT JOIN personal_receipt_v1.outbox v ON v.event_id::text=f.event_id
        ORDER BY f.observed_ms""",lab.behavior),
        copies=records("""
        SELECT stream,topic,topic_id,group_id,partition_id,record_offset,status,
               encode(sha256(value_bytes),'hex') AS sha,convert_from(value_bytes,'UTF8')::json->>'eventId' AS event
        FROM seen_record WHERE stream='LIVE' ORDER BY partition_id,record_offset""",lab.sql),
        items=lab.redis('SMEMBERS','seen:7').splitlines(),seen=lab.seen(),
        rows=int(lab.behavior('SELECT count(*) FROM user_behavior')),
        issued=records('SELECT version,from_ms,to_ms FROM experiment_effective_v1 ORDER BY from_ms',lab.sql))


def verify_flow(data):
    ui = data['ui']
    view = ui['view']
    require(view['measurable'] and view['policyVersion']=='natural-text-v1' and view['minRatioBps']==5000
            and view['minDurationMs']==1000 and view['expiresAt']-view['issuedAt']==300000, '签发策略漂移')
    require(ui['hidden'] and ui['hiddenStart']==ui['hiddenEnd']==0 and view['minRatioBps']<=ui['shown']<=10000
            and not ui['premature'] and ui['evidence']['durationMs'] >= 1000, '无前台资格')
    fact = data['fact']
    delivery = {r['exposure_id']:r for r in fact['delivery']}
    require(len(delivery)==len(fact['delivery']) and len(view['items'])>1, '缺交付或重复曝光')
    for item in view['items']:
        row=delivery[item['exposureId']]
        require((row['operation_id'],row['delivery_id'],str(row['item_id']),row['position'],row['receipt_ref']) ==
                (view['operationId'],view['deliveryId'],item['itemId'],item['position'],item['receiptRef'])
                and row['state']=='COMPLETE' and row['experiment_version']==data['version'], '浏览器签发未闭合')
    grpc=data['grpc']
    require(any(r in grpc['user'] and r.get('categories') and 'Comedy' in r['categories'] for r in grpc['a'])
            and any(r in grpc['content'] and {int(item['itemId']) for item in view['items']}<=set(r.get('items',[]))
                    for r in grpc['a']), '缺少双端兴趣或内容返回')
    exposure=view['items'][0]['exposureId']
    receipts={r['kind']:r for r in fact['receipt'] if r['exposure_id']==exposure}
    for kind in ('VISIBLE','CLICK'):
        r=receipts[kind]
        reply=ui[kind.lower()]
        require(r['traffic']=='ISOLATED' and reply['qualified'] and r['receipt_id']==reply['receiptId']
                and reply['commandId']==r['command_id'] and reply['exposureId']==exposure and r['accepted_ms']
                and all(r[k]==delivery[exposure][k] for k in ('operation_id','delivery_id','receipt_ref','item_id',
                        'user_id','position','scope','scene','bucket','experiment_version')), '事实归属不符')
    v,c=receipts['VISIBLE'],receipts['CLICK']
    require(v['ratio']>=5000 and v['duration_ms']>=1000 and v['visible'] and v['focused']
            and v['accepted_ms']<=c['observed_ms'] and v['visible_state']=='PUBLISHED'
            and c['status']=='PUBLISHED' and c['action']=='CLICK' and c['behavior_id'] and fact['rows']==1, '点击未闭合')
    stream=fact['seen']
    require(stream['binding']==['ReplicaSeenItemsSource','GrpcUserProfileReader','GrpcContentGateway']
            and stream['topic']==TOPIC and stream['leader']>=0 and stream['assigned'] and stream['active']
            and stream['begin']==0 and stream['end']==stream['committed']==len(fact['copies'])>=1, '位点或装配不符')
    for i,copy in enumerate(fact['copies']):
        require(copy==dict(stream='LIVE',topic=TOPIC,topic_id=stream['topicId'],group_id=stream['group'],
                           partition_id=0,record_offset=i,status='APPLIED',sha=c['wire_payload_sha256'],event=c['event_id']),
                '重投消息漂移')
    target = view['items'][0]['itemId']
    later = data['later']
    require(fact['items']==[target] and later['deliveryId']!=view['deliveryId'] and later['operationId']!=view['operationId']
            and later['items'] and target not in {i['itemId'] for i in later['items']},'新页未生效')


def lineage(periods, run):
    """仅在真实分期、执行制品和区间均齐全时交给 12。"""
    require(len(periods)==2, '缺双期签发')
    ledger=dict(run=run, source='ISOLATED')
    result=dict(trial=ledger)
    exposures=set()
    for stage,period in zip(('aa','ab'),periods):
        require(period['stage']==stage and period['source']=='ISOLATED' and period['delivery'], '期次不符')
        rows=period['delivery']
        first=rows[0]
        require(all(r['artifact'] and r['experiment_version']==first['experiment_version']
                    and r['scope']==first['scope'] and r['scene']==first['scene'] for r in rows), '制品或版本缺失')
        req={}
        visible,actions=[],[]
        owners={}
        for r in rows:
            exp=r['exposure_id']
            require(exp not in exposures, '曝光重复')
            exposures.add(exp)
            owners[exp]=r
            req.setdefault(r['operation_id'],dict(id=r['operation_id'],at=r['created'],member=period['member'],
                version=r['experiment_version'],user=r['user_id'],arm=r['bucket'],success=r['state']=='COMPLETE',
                exposures=[]))['exposures'].append(exp)
        for c in period['receipt']:
            r=owners[c['exposure_id']]
            require(c['traffic']=='ISOLATED' and c['accepted_ms'] and c['delivery_id']==r['delivery_id']
                    and c['item_id']==r['item_id'] and c['user_id']==r['user_id'], '回执不符')
            common=dict(user=r['user_id'],arm=r['bucket'],item=r['item_id'],traffic=c['traffic'],at=c['observed_ms'])
            if c['kind']=='VISIBLE':
                visible.append(dict(scope=r['scope'],scene=r['scene'],issued=r['issued_ms'],expires=r['expires_ms'],
                    qualified=c['visible'] and c['focused'] and c['ratio']>=5000 and c['duration_ms']>=1000,
                    fact=dict(common,id=c['exposure_id'],version=r['experiment_version'],accepted=True,
                              requested=r['requested'],served=r['served'],artifact=r['artifact'])))
            elif c['kind']=='CLICK':
                actions.append(dict(version=r['experiment_version'],action='CLICK',fact=dict(common,
                    id=c['event_id'],exposure=c['exposure_id'],verified=c['status']=='PUBLISHED')))
        start=min(r['at'] for r in req.values())
        end=max(r['issued_ms'] for r in rows)+1
        end=max([end]+[c['accepted_ms']+1 for c in period['receipt']])
        matches=[w for w in period['issued'] if w['version']==first['experiment_version'] and
                 w['from_ms']<=start<end<=w['to_ms']]
        require(len(matches)==1 and period['watermark']>=end+period['horizon'] and period['holesClosed'], '未成熟或无区间')
        ledger[stage]=dict(requests=list(req.values()),members=period['members'],expectedRequests=period['expected'],
                           effectiveFrom=matches[0]['from_ms'],effectiveTo=matches[0]['to_ms'])
        result[stage]=dict(plan=dict(start=start,end=end,version=first['experiment_version'],scope=first['scope'],
            scene=first['scene'],source='ISOLATED',horizon=period['horizon'],watermark=period['watermark'],
            holesClosed=period['holesClosed']),visible=visible,actions=actions)
    return result


# 仅导出专属库中的合成业务行；登录库、客户端配置、令牌和网关状态不进入联合恢复。
NATURAL_TABLES = ('preferences_v1.preference_head','personal_delivery_v1.policy',
                  'personal_delivery_v1.content_grant','personal_delivery_v1.delivery',
                  'personal_delivery_v1.delivery_snapshot')
BEHAVIOR_TABLES = ('user_behavior','behavior_event_source','behavior_event_outbox',
                   'personal_receipt_v1.exposure','personal_receipt_v1.command',
                   'personal_receipt_v1.fact','personal_receipt_v1.outbox')


def assert_recovery_rows(value):
    if isinstance(value,dict):
        for field,child in value.items():
            require(not any(k in field.lower() for k in ('token','secret','password','cookie','authorization','private_key')),
                    '禁止输出身份凭据')
            assert_recovery_rows(child)
    elif isinstance(value,list):
        for row in value:
            assert_recovery_rows(row)
    elif isinstance(value,str):
        require('bearer ' not in value.lower() and '-----BEGIN ' not in value,'禁止输出身份凭据')


def recovery_source(lab,info):
    tables={}
    for table in NATURAL_TABLES+BEHAVIOR_TABLES:
        query='SELECT * FROM '+table
        if table=='personal_delivery_v1.content_grant':
            query+=' WHERE item_id IN (SELECT item_id FROM personal_delivery_v1.delivery_snapshot)'
        tables[table]=records(query,lab.sql if table in NATURAL_TABLES else lab.behavior)
        require(tables[table],'缺少联合恢复事实 '+table)
    require(all(r['traffic']=='ISOLATED' for r in tables['personal_receipt_v1.exposure']) and
            all(r['scope']=='local48' and r['subject']==info['subject'] and r['source']==info['source']
                for r in tables['personal_delivery_v1.delivery']),'混入异源交付')
    assert_recovery_rows(tables)
    return json.dumps(dict(runId=lab.run_id,flowSha256=info['flowSha256'],tables=tables),
                      sort_keys=True,allow_nan=False,separators=(',',':')).encode()


def export_feed(lab, data):
    raw=(lab.out/'flow-joins.json').read_bytes()
    item=data['ui']['view']
    operation=str(uuid.UUID(item['operationId']))
    delivery,=records(f"""SELECT subject,source,size,issued_ms,expires_ms,operation_id,delivery_id
              FROM personal_delivery_v1.delivery WHERE operation_id='{operation}'""",lab.sql)
    batch=lab.root.parent/'isolated'/str(uuid.UUID(lab.run_id))
    require(batch==batch.resolve(),'拒绝外部导出地址')
    batch.mkdir(mode=0o700,parents=True,exist_ok=True)
    info=dict(subject=delivery['subject'],source=delivery['source'],size=delivery['size'],contextRef=operation,
              deliveryId=delivery['delivery_id'],issuedMs=delivery['issued_ms'],expiresMs=delivery['expires_ms'],
              runId=lab.run_id,orderedItemIds=[int(r['itemId']) for r in item['items']],flowSha256=sha256(raw).hexdigest())
    source=recovery_source(lab,info)
    info['naturalSha256']=sha256(source).hexdigest()
    for name,content in [('flow-joins',raw),('natural',source),('feed',json.dumps(info).encode())]:
        with (batch/(name+'.json')).open('xb') as stream:
            stream.write(content)


def wait_projected(lab):
    def ready():
        state=lab.seen()
        return state.get('active') and state['assigned'] and state['committed']==state['end']>0 and (
            lab.behavior("SELECT count(*) FROM behavior_event_outbox WHERE status<>'PUBLISHED'")=='0'
            and lab.behavior("SELECT count(*) FROM personal_receipt_v1.outbox WHERE state<>'PUBLISHED'")=='0')
    live.wait(ready)


def trap(sql, table, status):
    # 只在独占库的指定提交点阻塞，故障期不替换原始消息或改写回执。
    sql(f"""
    CREATE FUNCTION rx_stop() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN PERFORM pg_sleep(45); RETURN NEW; END $$;
    CREATE TRIGGER rx_stop BEFORE UPDATE ON {table} FOR EACH ROW
      WHEN (NEW.status='{status}') EXECUTE FUNCTION rx_stop();
    """)


def crash(lab, name, sql, table):
    live.wait(lambda:sql("SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() "
                         "AND wait_event='PgSleep' AND pid<>pg_backend_pid()")=='1')
    state=lab.seen()
    proc=lab.nodes[name]
    proc.kill()
    proc.wait(timeout=10)
    lab.remove(name,proc)
    sql(f'DROP TRIGGER rx_stop ON {table}; DROP FUNCTION rx_stop()')
    return dict(pid=proc.pid,exit=proc.returncode,seen=state)


def collect(mode, lab, proc, emit):
    send=lambda kind,**args:identity.rpc(proc, kind=kind, **args)
    version=lab.sql("SELECT version FROM experiment_head WHERE scope='local48' AND NOT writable")
    require(version, '必须使用只读实验首版')
    start=lab.seen()
    target=lab.net
    app=lab.login
    token=login(proc, app)
    emit('ready', dict(target=target,mode=mode,issuer=app.nonce,volumes=app.volumes,initial=start,
                       login=token,version=version,kafka=app.kafka,pids={k:v.pid for k,v in lab.nodes.items()}))
    if mode=='restart':
        trap(lab.behavior,'behavior_event_outbox','PUBLISHED')
        trap(lab.sql,'seen_record','APPLIED')
    if mode=='read-path':
        (lab.out/'pause').touch()
        live.wait(lambda:not lab.seen()['active'])
    ui=send('delivery')
    (lab.out/'ui.json').write_text(json.dumps(ui))
    if mode=='read-path':
        live.wait(lambda:lab.seen()['end']==1)
        raw=facts(lab)
        emit('fault',dict(target=target,fault='pause-seen',effective=not raw['seen']['active'],seen=raw['seen']))
        emit('observed',dict(target=target,paused=raw,page=send('page')))
        (lab.out/'pause').unlink()
        live.wait(lambda:lab.seen()['active'])
        emit('disabled',dict(target=target,effective=not lab.seen()['active']))
    if mode=='restart':
        sender=crash(lab,'behavior',lab.behavior,'behavior_event_outbox')
        consumer=crash(lab,'a',lab.sql,'seen_record')
        emit('fault',dict(target=target,fault='process-exit',effective=all(x['exit']<0 for x in (sender,consumer)),
                          sender=sender,consumer=consumer))
        emit('observed',dict(target=target,crash=facts(lab)))
        (lab.out/'seen.json').unlink()
        lab.service('behavior')
        lab.engine('a')
        lab.healthy('behavior')
        lab.healthy('a')
        live.wait(lambda:lab.seen().get('assigned'))
        emit('disabled',dict(target=target,effective=False,processes={k:lab.nodes[k].pid for k in ('a','behavior')}))
    wait_projected(lab)
    fact=facts(lab)
    page=send('page')
    require(page['status']==200,'翻页失败')
    data=dict(target=target,ui=ui,version=version,fact=fact,later=page['value'],grpc=rpc_evidence(lab))
    if mode=='visible-click':
        from batch2_experiment import capture_personal
        data['lineage']=capture_personal(lab,data)
    (lab.out/'flow-joins.json').write_text(json.dumps(data))
    verify_flow(data)
    if mode=='recover-receipt':
        receipts=send('receipt')
        login(proc,app,True)
        other=send('lookup',other=True)
        lab.sql("UPDATE preferences_v1.preference_head SET enabled=false")
        denied=send('lookup')
        emit('fault',dict(target=target,fault='receipt-loss',effective=receipts['lost']['status']==0,
                          upstream=receipts['origin']))
        emit('observed',dict(target=target,receipts=receipts,other=other,denied=denied,after=facts(lab)))
        lab.sql("UPDATE preferences_v1.preference_head SET enabled=true")
        emit('disabled',dict(target=target,effective=False,lookup=send('lookup')))
    if mode=='visible-click':
        export_feed(lab,data)
        data['sessionStatus']=send('session')['status']
        emit('observed',data)
    else:
        emit('recovered',dict(data,healthy=lab.seen()['active']))


def run_case(key, root, resources, emit):
    require(key in SCENARIOS,'未知场景')
    if key in ('35/gain','35/close') and not resources.get('m2'):
        emit('blocked',dict(reason='MAVEN_CACHE_REQUIRED'))
        return
    if key in ('35/gain','35/close'):
        return service_sessions(key,root,resources,emit)
    if not resources.get('images'):
        emit('blocked',dict(reason='IDENTITY_INPUTS_MISSING'))
        return
    if key=='35/device':
        # 14 的固定 Casdoor 映像不签发 sid。不得按调用者声明的设备号放行。
        emit('blocked',dict(reason='TRUSTED_SID_REQUIRED'))
        return
    if not resources.get('m2'):
        emit('blocked',dict(reason='MAVEN_CACHE_REQUIRED'))
        return
    if resources.get('pin')!=PIN or not all(resources.get(k) and Path(resources[k]).is_dir() for k in ('release','bge')):
        emit('blocked',dict(reason='RANK_RELEASE_REQUIRED'))
        return
    mode=key.split('/')[1]
    owner=label(resources['runId'],key)
    with ExitStack() as stack:
        app=identity.organization(stack,resources['runId'],key,'orgalpha')
        lab=Personal(resources,root,owner,stack,app)
        env=build(root,resources,owner)
        app.start()
        host=identity.snapshot(identity.run,app,resources)
        app.pg=host['containers'][resources['images'][1]]
        app.volumes=host['volumes']
        lab.run_id=resources['runId']
        lab.prepare()
        lab.boot()
        proc=browser(app,lab,env)
        collect(mode,lab,proc,emit)


def verify_case(spec,rows):
    ready=rows[0]['data']
    mode=ready['mode']
    if mode in ('gain','close'):
        return verify_sessions(mode,rows)
    state=ready['initial']
    require(ready['login']['status']==200 and len(ready['login']['challenge'])==43
            and state['begin']==state['committed']==state['end']==0 and state['active'] and state['assigned'],
            '非真实新登录或消费起点不符')
    data=rows[-1]['data']
    require(data['version']==ready['version'] and data['target']==ready['target']
            and data['fact']['seen']['topicId']==state['topicId'],'交付跨版本或跨主题')
    verify_flow(data)
    if mode=='recover-receipt':
        observed=rows[2]['data']
        receipts=observed['receipts']
        require(receipts['lost']['status']==0 and receipts['origin']==200 and receipts['lookup']['status']==200
                and receipts['lookup']['value']['qualified'] and receipts['same']['value']==data['ui']['click']
                and receipts['other']['value']['qualified'] and receipts['conflict']['status']==409
                and receipts['offline']['status']==0 and receipts['before']['status']==202
                and receipts['after']['status']==200 and receipts['after']['value']['qualified']
                and receipts['before']['value']['receiptId']==receipts['after']['value']['receiptId']
                and observed['other']['status'] in (403,404) and observed['denied']['status'] in (403,404)
                and rows[-2]['data']['lookup']['value']==data['ui']['click'] and observed['after']['rows']==2,
                '原号回查、拒绝或早到点击异常')
    elif mode=='restart':
        fault=rows[1]['data']
        crash=rows[2]['data']['crash']
        require(crash['seen']['committed']==0 and crash['seen']['end']==1 and crash['items']==data['fact']['items']
                and data['fact']['seen']['end']>=2 and all(fault[stage]['pid']==ready['pids'][k]
                    and fault[stage]['exit']<0 and rows[3]['data']['processes'][k]!=fault[stage]['pid']
                    for stage,k in [('sender','behavior'),('consumer','a')]),'发送或投影断点未生效')
    elif mode=='read-path':
        paused=rows[2]['data']['paused']
        page=rows[2]['data']['page']['value']
        target=data['fact']['items'][0]
        before={r['itemId'] for r in page['items']}
        require(not paused['items'] and paused['rows']==1 and not paused['seen']['active']
                and paused['seen']['committed']==0 and paused['seen']['end']==1 and target in before
                and before.intersection(r['itemId'] for r in data['later']['items'])
                and len({page['operationId'],data['ui']['view']['operationId'],data['later']['operationId']})==3,
                '未证明实际读取副本')
    else:
        require(mode=='visible-click' and (ready['login']['sid'] or data['sessionStatus'] in (403,404)), '缺少无设备拒绝证据')
    return 'PASS','PERSONAL_'+mode.upper().replace('-','_')


def service_sessions(key,root,resources,emit):
    """服务层单列验证。真实登录没有可信设备时只能保留测量，不能代替浏览器正例。"""
    import xml.etree.ElementTree as ET
    mode=key.split('/')[1]
    owner=label(resources['runId'],key)
    emit('ready',dict(mode=mode,target=owner,source='SERVICE_FIXTURE'))
    suites={'SessionRankingIT':'recsys-rec-engine','PersonalSessionPostgresTest':'recsys-behavior'}
    if mode=='close':
        suites['SessionProjectionTest']='recsys-streaming'
    env={k:v for k,v in os.environ.items() if k in ('PATH','JAVA_HOME','USER','HOME','TMPDIR','LANG')}
    destination=root/'session-deltas.json'
    env.update(BATCH2_SESSION_OUTPUT=str(destination),JAVA_TOOL_OPTIONS='-XX:ActiveProcessorCount=2 -Drecsys.owner='+owner)
    started=time.time_ns()
    execute(['mvn','-o','-B','-Dmaven.repo.local='+resources['m2'],'-am','-pl',','.join(suites.values()),
             '-Dsurefire.failIfNoSpecifiedTests=false','-Dtest='+','.join(suites),'test'],root/'service.log',540,env)
    ran=[]
    for name,module in suites.items():
        path,=(PROJECT/module/'target/surefire-reports').glob('TEST-*.'+name+'.xml')
        require(path.stat().st_mtime_ns>=started,'旧测试记录')
        for test in ET.parse(path).findall('testcase'):
            require(not list(test.findall('failure')+test.findall('error')+test.findall('skipped')), '失败或跳过')
            ran.append(test.attrib['name'])
    samples=json.loads(destination.read_bytes())
    if mode=='close':
        emit('fault',dict(target=owner,fault='revoke',effective='hiddenStopRevocationExpiryAndConcurrentNewOpen' in ran,
                          active=[s for s in samples if s['mode']=='ACTIVE']))
    emit('observed',dict(target=owner,samples=samples,methods=ran))
    if mode=='close':
        emit('disabled',dict(target=owner,effective=False,expired=[s for s in samples if s['mode']=='EXPIRED']))
        emit('recovered',dict(target=owner,healthy='restartAtCheckpointDoesNotRestoreDeletedInterest' in ran,
                              closed=[s for s in samples if s['mode']=='CLOSED']))


def verify_sessions(mode,rows):
    observation=rows[2 if mode=='close' else 1]['data']
    require(rows[0]['data']['source']=='SERVICE_FIXTURE','不可混入浏览器')
    samples=observation['samples']
    methods={'independentlyRankBothOrdersAndExpire','singleDeviceOwnershipAndOutOfOrderEventsCloseWithoutReviving',
             'hiddenStopRevocationExpiryAndConcurrentNewOpen','projectionInsertFailureRollsBackInterestAndSequence'}
    if mode=='close':
        methods.update({'restartAtCheckpointDoesNotRestoreDeletedInterest','generationAndAbsoluteExpirationAreAtomic'})
        for index,key,phase in [(1,'active','ACTIVE'),(3,'expired','EXPIRED'),(4,'closed','CLOSED')]:
            require(rows[index]['data'][key]==[s for s in samples if s['mode']==phase],'非同源关闭证据')
    require(methods==set(observation['methods']) and len(samples)==16,'服务层验证不完整')
    device_refs={}
    categories={name:sha256(('personal-v1\nsession-category\n'+name).encode()).hexdigest() for name in ('A','B')}
    for n,row in enumerate(samples):
        device,case,now,state=row['device'],row['mode'],row['now'],row['snapshot']
        require(device==('AB' if n<8 else 'BA') and
                case==['OFF','MISSING','EMPTY','ACTIVE','DECAY','TURN','EXPIRED','CLOSED'][n%8],'场景缺失')
        require(state['traffic']=='ISOLATED' and state['sessionRef']==device_refs.setdefault(device,state['sessionRef'])
                and state['active']==(case!='CLOSED') and (now>=state['expiresAt'])==(case in ('EXPIRED','CLOSED')),
                '会话状态漂移')
        points=[dict(item=p['item'],click=p['clicked'],at=p['occurredMs'],category=p['category'],
                     dwell=p['dwellMs'],play=p['playMs']) for p in state['recent']]
        count={'ACTIVE':1,'DECAY':1,'TURN':2,'EXPIRED':2}.get(case,0)
        require([p['category'] for p in points]==[categories[c] for c in device[:count]],'跨设备信号')
        expected=[]
        for i,category,score in [(1,'A',.8),(2,'B',.83)]:
            actual=rescore(score,categories[category],points,now) if now<state['expiresAt'] else score
            expected.append((i,actual))
        expected.sort(key=lambda pair:(-pair[1],pair[0]))
        require(len(row['ranking'])==2 and all(i==j and abs(a-b)<=1e-9
                for (i,a),(j,b) in zip(expected,row['ranking'])),'分值或顺序错误')
    require(len(set(device_refs.values()))==2,'会话复用')
    return 'MEASURED','SERVICE_ONLY_NO_BROWSER_SESSION'


def merge_extension(stage,result,extension):
    """只增加图片事实和带域前缀的版本引用，不覆盖交付/会话证据。"""
    from batch2_windows import digest
    if stage in ('seed','delta','read'):
        key='restored' if stage=='read' else 'expected'
        extra=extension[key]
        require(extra and all(row['key'].startswith('41/') for row in extra),'增量键跨域')
        result[key]=result[key]+extra
    if stage in ('seed','replay'):
        result['refs'].update({'41/'+k:v for k,v in extension['refs'].items()})
    if stage in ('delta','replay'):
        result['watermarks']={k:digest([result['watermarks'][k],extension['watermarks'][k]])
                              for k in ('revocation','deletion')}
    if stage=='delta':
        result['commits']=sorted(result['commits']+extension['commits'],key=lambda r:r['atMs'])
    require(not extension.get('offsets') and not extension.get('resumed') and not extension.get('faults'),
            '图片域产生了未登记的独立来源')
    return result


def frozen_natural(ctx):
    """两模式的 15 运行号不能相同，拒绝自行挑选旧目录或信任新写入的摘要。"""
    base=ctx['data']/'isolated'
    index=base/'natural-inputs.json'
    require(index.is_file() and index==index.resolve(),'NATURAL_SOURCE_BINDINGS_MISSING')
    bindings=json.loads(index.read_bytes())
    require(set(bindings)=={'in-process','grpc'} and len({item['runId'] for item in bindings.values()})==2,
            'NATURAL_SOURCE_REUSED')
    pin=bindings[ctx['mode']]
    run=str(uuid.UUID(pin['runId']))
    folder=base/run

    def load(name,expected):
        path=folder/(name+'.json')
        require(path.resolve()==path and path.is_file(),'自然域输入越界')
        raw=path.read_bytes()
        require(sha256(raw).hexdigest()==expected,'自然域实链输入漂移')
        return json.loads(raw)
    info=load('feed',pin['feedSha256'])
    flow=load('flow-joins',info['flowSha256'])
    source=load('natural',info['naturalSha256'])
    require(info['runId']==source['runId']==run and source['flowSha256']==info['flowSha256']
            and info['contextRef']==flow['ui']['view']['operationId'],'自然域批次不匹配')
    verify_flow(flow)
    tables=source['tables']
    require(set(tables)==set(NATURAL_TABLES+BEHAVIOR_TABLES) and all(tables.values())
            and all(row['traffic']=='ISOLATED' for row in tables['personal_receipt_v1.exposure']),
            '缺少隔离原文或混入非隔离流量')
    assert_recovery_rows(tables)
    return info,flow,tables


def natural_init(ctx,sql):
    info,flow,tables=frozen_natural(ctx)
    state=ctx['state']
    extended=ctx['phase']=='extended'
    projection=dict(subject=info['subject'],source=info['source'],view=flow['ui']['view'],
                    click=flow['ui']['click']['commandId'],extended=extended)
    if extended:
        projection.update(device=secrets.token_hex(32),open=str(uuid.uuid4()),close=str(uuid.uuid4()))
    with (ctx['root']/'natural-source.json').open('x') as out:
        json.dump(projection,out)
    state.update(projection=projection,run=info['runId'],revoke=str(uuid.uuid4()))
    schema=(PROJECT/'recsys-offline/sql/01_schema.sql').read_text()
    sql("CREATE TABLE app_user(user_id bigint PRIMARY KEY); COMMENT ON TABLE app_user IS '恢复来源'; "
        "COMMENT ON COLUMN app_user.user_id IS '合成用户'; INSERT INTO app_user VALUES(7);"+
        schema[schema.index('CREATE TABLE IF NOT EXISTS user_behavior'):])
    install(sql,'recsys-user','preferences')
    install(sql,'recsys-rec-engine','personal-delivery',1)
    install(sql,'recsys-behavior','behavior-events')
    install(sql,'recsys-behavior','personal-receipt',2 if extended else 1)
    # 仅替换本次空库迁移自动生成的空来源。历史原始主键、摘要及外键按生成顺序导入。
    require(sql('SELECT count(*) FROM behavior_event_outbox')=='0','目标库已存在行为')
    statements=['BEGIN','TRUNCATE behavior_event_source CASCADE']
    for table in NATURAL_TABLES+BEHAVIOR_TABLES:
        body=json.dumps(tables[table],allow_nan=False).encode().hex()
        statements.append(f"INSERT INTO {table} SELECT * FROM json_populate_recordset(NULL::{table},"
                          f"convert_from(decode('{body}','hex'),'UTF8')::json)")
    statements+=["SELECT setval(pg_get_serial_sequence('user_behavior','id'),max(id)) FROM user_behavior",'COMMIT']
    sql(';'.join(statements))
    click,=[r for r in flow['fact']['receipt'] if r['kind']=='CLICK']
    state['independent']=dict(delivery=info['deliveryId'],receipt=click['receipt_id'],event=click['event_id'],
                              observed=click['observed_ms'],wire=click['wire_payload_sha256'],behavior=click['behavior_id'],
                              item=click['item_id'],subject=info['subject'])


def natural_observe(stage,ctx):
    """可单独复验的历史回查、撤权、35 服务层及 41 图片恢复，缺双版本时不得签发兼容结论。"""
    from batch2_windows import digest,joint_step,check_joint_pg
    state=ctx.get('state',{})
    cls='com.recsys.platform.batch2.Batch2PersonalHost'
    if stage=='cleanup':
        return joint_step(stage,ctx,'natural',MODULES,cls)
    check_joint_pg(ctx,'natural')
    pg=ctx['pg']
    order=[('seed','old'),('delta','old'),('replay','new'),('read','new'),('replay','return'),('read','return')]
    pos=state.get('pos',0)
    require(pos<len(order) and order[pos]==(stage,ctx['site']),'自然域阶段错序')

    def sql(statement):
        return subprocess.run(['psql','-XAtq','-v','ON_ERROR_STOP=1'],env=dict(pg,PATH=os.environ['PATH']),
                              input=statement,text=True,capture_output=True,check=True,timeout=60).stdout.strip()
    if stage=='seed':
        natural_init(ctx,sql)
    if stage in ('delta','replay'):
        changed=sql("UPDATE preferences_v1.preference_head SET enabled=false WHERE enabled RETURNING user_id")
        require(changed==('' if ctx['site']=='return' else '7'),'撤权对象不符')
        revoked_ms=time.time_ns()//1000000
    observed=joint_step(stage,ctx,'natural',MODULES,cls)
    row,=records("""SELECT e.delivery_id AS delivery,f.receipt_id AS receipt,f.event_id AS event,
        f.observed_ms AS observed,b.id AS behavior,o.wire_payload_sha256 AS wire,b.item_id AS item,
        e.subject,h.enabled FROM personal_receipt_v1.fact f
        JOIN personal_receipt_v1.exposure e USING(scope,exposure_id)
        JOIN personal_delivery_v1.delivery_snapshot s USING(scope,delivery_id,exposure_id,receipt_ref,item_id)
        JOIN preferences_v1.preference_head h USING(scope,subject,source,user_id)
        JOIN user_behavior b ON b.id=f.behavior_id AND b.action='CLICK' AND b.item_id=e.item_id
        JOIN behavior_event_outbox o ON o.event_id=f.event_id AND o.behavior_id=b.id
        WHERE f.kind='CLICK' AND o.status='PUBLISHED'""",sql)
    seed=stage=='seed'
    expected=[dict(key='15/'+state['run'],fields=dict(state['independent'],enabled=seed))]
    actual=[dict(key='15/'+state['run'],fields=row)]
    require(row['delivery']==observed['delivery'] and row['receipt']==observed['receipt'] if seed else
            observed['delivery']==observed['receipt']=='FORBIDDEN','回查未按授权状态处理')
    session=[]
    if ctx['phase']=='extended':
        if seed:
            state['session']=observed['session']
        session=records("SELECT session_ref AS ref,generation,closed FROM personal_receipt_v1.session_owner",sql)
        one,=session
        key='35/'+state['session']
        expected.append(dict(key=key,fields=dict(ref=state['session'],generation=1 if seed else 2,closed=not seed)))
        actual.append(dict(key=key,fields=one))
    require(expected==actual,'自然域恢复读数与原始事实不符')
    marks=dict(revocation=digest(records('SELECT subject,source,enabled FROM preferences_v1.preference_head WHERE NOT enabled',sql)),
               deletion=digest(session+records('SELECT item_id FROM personal_delivery_v1.content_grant WHERE NOT enabled ORDER BY item_id',sql)))
    refs=dict(migration=digest(records('SELECT version,script_sha256 FROM behavior_event_schema_history ORDER BY version',sql)),
              configVersion=digest(records('SELECT version,traffic,ratio,duration_ms,ttl_ms FROM personal_delivery_v1.policy',sql)),
              eventVersion=digest(records('SELECT event_type,schema_version FROM behavior_event_outbox ORDER BY event_id',sql)))
    if seed:
        return dict(expected=expected,offsets=[],refs=refs)
    if stage=='delta':
        commits=[dict(commitId=state['revoke'],atMs=revoked_ms)]
        if session:
            commits.append(dict(commitId=state['projection']['close'],atMs=observed['closedMs']))
        return dict(expected=expected,commits=commits,watermarks=marks)
    if stage=='replay':
        return dict(watermarks=marks,refs=refs)
    return dict(restored=actual,resumed=[],faults=[])


def recovery_step(stage,ctx):
    result=natural_observe(stage,ctx)
    if ctx.get('phase')=='extended' and (stage!='cleanup' or 'images' in ctx.get('state',{})):
        import batch2_images
        child=dict(ctx,root=ctx['root']/'images',state=ctx['state'].setdefault('images',{}))
        result=merge_extension(stage,result,batch2_images.recovery_step(stage,child))
    # 版本材料由正式交接提供。只有独立事实时交由联合恢复的版本校验明确拒绝。
    return result
