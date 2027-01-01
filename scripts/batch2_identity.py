"""14 独立组织、真实 PKCE 和授权守卫的回环验收。旧版只做签发准备，保留归档契约。"""

import base64
import json
import os
import re
import runpy
import secrets
import select
import signal
import subprocess
import tempfile
import urllib.error
import uuid
from contextlib import ExitStack
from hashlib import sha256
from pathlib import Path

from check_local_authz import COMMIT, IMAGE, TAG, source_path

LOGIN = runpy.run_path(str(Path(__file__).with_name('test-authorized-flow.py')))
IMAGES = (LOGIN['ISSUER_IMAGE'], LOGIN['PG_IMAGE'], TAG)


def inputs(command):
    """只读检查固定授权源码及本地镜像，不从当前工作区临时拼装授权实现。"""
    if command('git', '-C', str(source_path()), 'rev-parse', '--verify', COMMIT + '^{commit}') != COMMIT:
        raise ValueError('授权源码不符')
    ids = [command('docker', 'image', 'inspect', '--format', '{{.Id}}', ref) for ref in IMAGES]
    if ids[2] != IMAGE or any(not re.fullmatch(r'sha256:[0-9a-f]{64}', value) for value in ids):
        raise ValueError('授权镜像不符')
    return {'auth': COMMIT, 'images': ids}


def remaining(command, owners, volumes):
    """跨进程检查包括启动后尚未写入容器 ID 的中断。只读，不按名字删除。"""
    pending = []
    for owner in owners:
        if not re.fullmatch('[0-9a-f]{14}', owner):
            raise ValueError('隔离资源标签无效')
        for kind, flags in [('container', ['-a']), ('network', [])]:
            pending.extend(
                command(
                    'docker',
                    kind,
                    'ls',
                    '-q',
                    '--no-trunc',
                    *flags,
                    '--filter',
                    'label=recsys.authorized=' + owner,
                ).splitlines()
            )
    if volumes:
        pending.extend(sorted(set(volumes) & set(command('docker', 'volume', 'ls', '-q').splitlines())))
    return pending


def snapshot(command, app, expected):
    label = 'label=' + app.label
    (network,) = command('docker', 'network', 'ls', '-q', '--no-trunc', '--filter', label).splitlines()
    ids = command('docker', 'container', 'ls', '-aq', '--no-trunc', '--filter', label).splitlines()
    if len(ids) != 2 or not all(re.fullmatch('[0-9a-f]{64}', k) for k in [network, *ids]):
        raise ValueError('签发方容器或网络不完整')
    images, volumes = {}, []
    for key in ids:
        # 仅取必要字段，不读取口令或容器环境。
        fmt = '{{.Image}} {{.State.Running}} {{range .NetworkSettings.Networks}}{{.NetworkID}}{{end}}'
        image, running, bound = command('docker', 'inspect', '--type', 'container', '-f', fmt, key).split()
        if running != 'true' or bound != network or image in images:
            raise ValueError('签发方资源不匹配')
        images[image] = key
        mounts = json.loads(command('docker', 'inspect', '-f', '{{json .Mounts}}', key))
        volumes.extend(m['Name'] for m in mounts if m['Type'] == 'volume')
    issuer, pg = expected['images'][:2]
    if set(images) != {issuer, pg}:
        raise ValueError('签发方镜像漂移')
    database, system_id = command(
        'docker',
        'exec',
        images[pg],
        'psql',
        '-XAt',
        '-U',
        'postgres',
        '-d',
        'casdoor',
        '-c',
        'SELECT current_database(),system_identifier FROM pg_control_system()',
    ).split('|')
    discovery = LOGIN['local'](app.url + '/.well-known/openid-configuration')
    if (
        database != 'casdoor'
        or not system_id.isdigit()
        or not all(
            discovery[k].startswith(app.url + '/')
            for k in ('authorization_endpoint', 'token_endpoint', 'jwks_uri')
        )
    ):
        raise ValueError('身份库或签发端点不符')
    return {
        'owner': app.nonce,
        'client': app.client,
        'organization': app.organization,
        'network': network,
        'containers': images,
        'volumes': volumes,
        'systemId': system_id,
        'database': database,
        'issuerPort': app.port,
        'scope': app.scope,
    }


def provision(command, expected, emit):
    """先持久化本批随机标签，再启动。退出沿用登录夹具的全 ID 与标签双核对。"""
    with ExitStack() as stack:
        for org in ('orgalpha', 'orgbeta'):
            directory = Path(stack.enter_context(tempfile.TemporaryDirectory(prefix='rx-id-')))
            app = LOGIN['IsolatedLogin'](directory, LOGIN['loopback'](LOGIN['free_port']()))
            app.organization = org
            app.client = app.base + '-org-' + org
            app.username = 'reviewer'
            emit('intent', {'owner': app.nonce, 'organization': org})
            stack.enter_context(app.stack)
            app.start()
            emit('issuer', snapshot(command, app, expected))
    # 完成了真实发现和应用注册。未取得 PKCE 及服务端权限矩阵时不得出具登录通过证明。
    emit('blocked', {'reason': 'ACCESS_MATRIX_REQUIRED'})


# 专项由固定驱动调度，不接受计划传入的命令或任意服务地址。
SCENARIOS = {
    '14/two-org': {'requires': [], 'fault': None},
    '14/revoke': {'requires': ['14/two-org'], 'fault': 'revoke'},
}
PROJECT = LOGIN['ROOT']
ORGS = ('orgalpha', 'orgbeta')
ROLES = ('bound', 'unbound', 'manager', 'maker', 'reviewer', 'reader', 'denied')
run, local, port, url = (LOGIN[k] for k in ('run', 'local', 'free_port', 'loopback'))


def check(condition, message):
    if not condition:
        raise ValueError(message)


def owner(run_id, case, org):
    return sha256(f'{run_id}/14/{case}/{org}'.encode()).hexdigest()[:14]


def remaining_case(resources, rows):
    """即使第一条观察前中断也能从 begin 复原两个标签。"""
    case = rows[0]['binding']['case']
    owners = [owner(resources['runId'], case, org) for org in ORGS]
    volumes = [v for row in rows for host in row['data'].get('hosts', []) for v in host['volumes']]
    pending = remaining(run, owners, volumes)
    # 仅匹配自有运行目录，不导出其他进程的命令行。
    for label in owners:
        found = subprocess.run(
            ['pgrep', '-f', 'rx14-' + label + '-'], check=False, capture_output=True, text=True, timeout=5
        )
        check(found.returncode in (0, 1), 'cannot inspect identity processes')
        pending.extend(found.stdout.splitlines())
    return pending


def build(directory, cache):
    """构建先于业务环境启动。锁定相邻仓库的归档，不从可变工作区执行。"""
    env = {
        k: v
        for k, v in os.environ.items()
        if k in ('HOME', 'TMPDIR', 'PATH', 'USER', 'LANG', 'JAVA_HOME', 'PLAYWRIGHT_BROWSERS_PATH')
    }
    mvn = ['mvn', '-B', '-o', '-Dmaven.repo.local=' + str(cache), '-DskipTests']
    run('git', '-C', str(source_path()), 'archive', '-o', str(directory / 'auth.tar'), COMMIT)
    run('tar', '-xf', str(directory / 'auth.tar'), '-C', str(directory))
    run(
        *mvn,
        '-f',
        str(directory / 'pom.xml'),
        '-pl',
        'auth-platform-server',
        '-am',
        'package',
        env=env,
        timeout=240,
    )
    run(
        *mvn,
        '-f',
        str(PROJECT / 'pom.xml'),
        '-pl',
        'recsys-gateway,recsys-advertiser',
        '-am',
        'package',
        'dependency:build-classpath',
        '-Dmdep.outputFile=target/identity-deps.txt',
        '-DincludeScope=test',
        env=env,
        timeout=360,
    )
    target = PROJECT / 'recsys-advertiser/target'
    deps = os.pathsep.join(
        [str(directory), str(target / 'classes'), (target / 'identity-deps.txt').read_text().strip()]
    )
    run(
        'javac',
        '-proc:none',
        '-cp',
        deps,
        '-d',
        str(directory),
        str(PROJECT / 'scripts/Batch2IdentityHost.java'),
        env=env,
    )
    return env, deps


def stop(proc):
    if proc.poll() is None and proc.stdin and not proc.stdin.closed:
        proc.stdin.close()
        try:
            proc.wait(timeout=3)
        except subprocess.TimeoutExpired:
            pass
    if proc.poll() is None:
        os.killpg(proc.pid, signal.SIGTERM)
        try:
            proc.wait(timeout=10)
        except subprocess.TimeoutExpired:
            os.killpg(proc.pid, signal.SIGKILL)
            proc.wait(timeout=5)


def launch(app, name, args, env, cwd=PROJECT, pipe=False):
    with (app.directory / (name + '.log')).open('wb') as log:
        proc = subprocess.Popen(
            args,
            env=env,
            cwd=cwd,
            stdin=subprocess.PIPE if pipe else subprocess.DEVNULL,
            stdout=subprocess.PIPE if pipe else log,
            stderr=log,
            start_new_session=True,
            text=True,
        )
    app.stack.callback(stop, proc)
    return proc


def rpc(browser, **message):
    browser.stdin.write(json.dumps(message) + '\n')
    browser.stdin.flush()
    check(select.select([browser.stdout], [], [], 75)[0], 'browser timeout')
    result = json.loads(browser.stdout.readline())
    check('error' not in result, 'browser ' + str(result.get('error')))
    return result


def wait(probe, name):
    def ready():
        try:
            return probe()
        except (OSError, RuntimeError):
            return False

    LOGIN['until'](ready, 75, name)


def sql(app, query, issuer=False):
    return run(
        'docker',
        'exec',
        '-i',
        app.pg if issuer else app.db,
        'psql',
        '-XAtq',
        '-v',
        'ON_ERROR_STOP=1',
        '-U',
        'postgres',
        '-d',
        'casdoor' if issuer else 'identity',
        stdin=query,
    )


def register(app):
    initial = sql(
        app,
        "SELECT client_id||':'||client_secret FROM application WHERE owner='admin' AND name='app-built-in'",
        True,
    )
    auth = 'Basic ' + base64.b64encode(initial.encode()).decode()
    # 第二个合法应用使用同一签发方、组织和用户，单独隔离受众拒绝。
    other = 'other' + app.nonce
    app.other_client = other + '-org-' + app.organization
    response = local(
        app.url + '/api/add-application',
        {
            'owner': 'admin',
            'name': other,
            'displayName': 'Other client',
            'clientId': other,
            'organization': 'built-in',
            'cert': 'cert-built-in',
            'isShared': True,
            'orgChoiceMode': 'Input',
            'clientSecret': secrets.token_hex(24),
            'enablePassword': True,
            'enableSignUp': False,
            'enableSigninSession': False,
            'grantTypes': ['authorization_code', 'refresh_token'],
            'redirectUris': [app.callback + '/callback'],
            'signinMethods': [{'name': 'Password', 'displayName': 'Password', 'rule': 'All'}],
            'providers': [],
            'expireInHours': 1,
            'refreshExpireInHours': 2,
            'tokenFormat': 'JWT',
            'tokenSigningMethod': 'RS256',
        },
        auth,
    )
    check(response['status'] == 'ok' and response['data'], 'second client')
    app.subjects = {
        'bound': app.subject,
        'unbound': sql(
            app, f"""SELECT id FROM "user" WHERE owner='{app.organization}' AND name='unbound'""", True
        ),
    }
    app.passwords = {'bound': app.password, 'unbound': app.unbound_password}
    for role in ROLES[2:]:
        app.subjects[role] = str(uuid.uuid4())
        app.passwords[role] = 'Test_' + secrets.token_hex(16) + '4'
        group = 'admins' if role == 'manager' else 'advertisers'
        reply = local(
            app.url + '/api/add-user',
            {
                'owner': app.organization,
                'name': role,
                'id': app.subjects[role],
                'displayName': role,
                'type': 'normal-user',
                'password': app.passwords[role],
                'isAdmin': False,
                'signupApplication': app.base,
                'groups': [app.organization + '/' + group],
            },
            auth,
        )
        check(reply['status'] == 'ok' and reply['data'], 'user provisioning')


def database(app, env, host):
    password = secrets.token_hex(24)
    pg = port()
    app.db = app.container(
        '-p',
        f'127.0.0.1:{pg}:5432',
        '-e',
        'POSTGRES_PASSWORD',
        '-e',
        'POSTGRES_DB=identity',
        IMAGES[1],
        env=dict(env, POSTGRES_PASSWORD=password),
    )
    wait(
        lambda: (
            'accepting connections'
            in run('docker', 'exec', app.db, 'pg_isready', '-h', '127.0.0.1', '-U', 'postgres')
        ),
        'business database',
    )
    check(run('docker', 'port', app.db, '5432/tcp') == f'127.0.0.1:{pg}', 'database binding')
    host['business'] = app.db
    host['volumes'].extend(
        m['Name']
        for m in json.loads(run('docker', 'inspect', '-f', '{{json .Mounts}}', app.db))
        if m['Type'] == 'volume'
    )
    host['businessSystemId'] = sql(app, 'SELECT system_identifier FROM pg_control_system()')

    def ref(kind, value):
        return sha256(
            f'personal-v1\n{kind}\n{app.scope}\n{app.url}\n{app.organization}\n{value}'.encode()
        ).hexdigest()

    migration = PROJECT / 'recsys-user/src/main/resources/db/preferences/V001__preference.sql'
    sql(
        app,
        'CREATE TABLE app_user(user_id bigint PRIMARY KEY); INSERT INTO app_user VALUES(7);'
        + migration.read_text()
        + f"""
        INSERT INTO preferences_v1.preference_head(scope,subject,source,user_id,approval,enabled,valid_until,
            soft_ttl_seconds,block_ttl_seconds,soft_permille,sessions)
        VALUES('{app.scope}','{ref('subject', app.subject)}','{ref('client', app.client)}',7,'isolated',true,
            now()+interval '1 hour',60,0,500,true);
        CREATE TABLE rehearsal(object_id bigint,command_id text,actor text,PRIMARY KEY(object_id,command_id));""",
    )
    return {'RX_PORT': str(pg), 'RX_PASSWORD': password}


def java(app):
    return ['java', '-XX:ActiveProcessorCount=2', '-Xmx384m', '-Duser.home=' + str(app.directory)]


def auth_server(app):
    proc = launch(
        app,
        'auth',
        java(app) + ['-jar', app.jar, '--server.address=127.0.0.1', '--server.port=' + app.auth.rsplit(':', 1)[1]],
        app.auth_env,
    )
    wait(lambda: local(app.auth + '/actuator/health')['status'] == 'UP', 'auth-platform')
    return proc


def authorization(app, env, directory, host):
    spice, key = port(), secrets.token_hex(24)
    host['spice'] = app.container(
        '-p',
        f'127.0.0.1:{spice}:8443',
        '-e',
        'SPICEDB_GRPC_PRESHARED_KEY',
        IMAGE,
        'serve',
        '--http-enabled',
        '--http-addr=:8443',
        '--dispatch-cluster-enabled=false',
        env=dict(env, SPICEDB_GRPC_PRESHARED_KEY=key),
    )
    check(run('docker', 'port', host['spice'], '8443/tcp') == f'127.0.0.1:{spice}', 'spicedb binding')
    schema = (
        (directory / 'auth-platform-core/src/main/resources/schemas/recsys.zed').read_text()
        + '\n'
        + (PROJECT / 'recsys-advertiser/src/test/resources/console-resources.zed').read_text()
    )
    wait(
        lambda: local(url(spice) + '/v1/schema/write', {'schema': schema}, 'Bearer ' + key) is not None, 'SpiceDB'
    )
    app.auth, app.token = url(port()), secrets.token_hex(24)
    app.auth_env = dict(
        env,
        SPICEDB_HTTP=url(spice),
        SPICEDB_KEY=key,
        AUTHZ_SERVER_SECURITY_ENABLED='true',
        AUTHZ_SERVER_TOKEN=app.token,
    )
    app.jar = directory / 'auth-platform-server/target/auth-platform-server-0.1.0-SNAPSHOT.jar'
    app.server = auth_server(app)
    check(grants(app, 'TOUCH') == [True] * 6, 'initial grants not effective')


def grants(app, operation):
    updates = []

    def grant(kind, obj, relation, role):
        updates.append(
            {
                'resource': {'type': kind, 'id': obj},
                'relation': relation,
                'operation': operation,
                'subject': {'type': 'user', 'id': app.subjects[role]},
            }
        )

    scoped = 'v1/' + app.scope + '/Nw'
    grant('incident', scoped, 'grant_view', 'manager')
    for role in ROLES[3:]:
        grant('advertiser', '7', 'owner', role)
        if role != 'denied':
            grant('ad_operations', scoped, 'grant_finance_read', role)
    grant('ad_operations', scoped, 'grant_finance_make', 'maker')
    grant('ad_operations', scoped, 'grant_finance_review', 'reviewer')
    # 只撤受限动作，把底层 owner 留作反例，避免被另一层拒绝掩盖。
    local(
        app.auth + '/v1/relationships',
        {'updates': [u for u in updates if operation == 'TOUCH' or u['resource']['type'] != 'advertiser']},
        'Bearer ' + app.token,
    )
    return [
        local(
            app.auth + '/v1/check',
            {
                'subject': u['subject'],
                'resource': u['resource'],
                'permission': u['relation'][6:],
                'consistency': {'mode': 'full'},
            },
            'Bearer ' + app.token,
        )['allowed']
        for u in updates
        if u['resource']['type'] != 'advertiser'
    ]


def direct(endpoint):
    try:
        local(endpoint + '/api/me/preferences')
    except urllib.error.HTTPError as error:
        return {
            'code': error.code,
            'layer': error.headers.get('X-Identity-Decision', 'edge'),
            'payload': 'unexpected' if b'pilot-' in error.read() else 'none',
        }
    return {'code': 200, 'layer': 'unknown', 'payload': 'unexpected'}


def start(app, directory, env, deps, expected):
    app.start()
    host = snapshot(run, app, expected)
    app.pg = host['containers'][expected['images'][1]]
    register(app)
    business = database(app, env, host)
    authorization(app, env, directory, host)
    backend, edge = port(), port()
    app.backend = url(backend)
    common = dict(
        env,
        RECSYS_SECURITY_ENABLED='true',
        RECSYS_PERSONAL_ENABLED='true',
        RECSYS_INTEGRATION_SCOPE=app.scope,
        RECSYS_INTERNAL_SECRET=app.token_key,
    )
    launch(
        app,
        'service',
        java(app) + ['-cp', deps, 'Batch2IdentityHost', str(backend)],
        dict(
            common,
            **business,
            RECSYS_AUTHZ_MODE='enforce',
            AUTHZ_SERVER_URL=app.auth,
            AUTHZ_CLIENT_TOKEN=app.token,
        ),
    )
    jars = list(PROJECT.glob('recsys-gateway/target/recsys-gateway-*[0-9T].jar'))
    check(len(jars) == 1, 'gateway artifact')
    launch(
        app,
        'edge',
        java(app)
        + [
            '-jar',
            jars[0],
            '--spring.profiles.active=static',
            '--server.address=127.0.0.1',
            '--server.port=' + str(edge),
            '--spring.cloud.nacos.config.enabled=false',
            '--spring.cloud.nacos.discovery.enabled=false',
            '--spring.cloud.nacos.config.import-check.enabled=false',
            '--management.tracing.enabled=false',
            '--recsys.security.token-ttl-seconds=30',
        ],
        dict(
            common,
            RECSYS_PERSONAL_CLIENT_ID=app.client,
            RECSYS_EDGE_CASDOOR='true',
            CASDOOR_ISSUER=app.url,
            CASDOOR_JWKS=local(app.url + '/.well-known/openid-configuration')['jwks_uri'],
            CASDOOR_ORG=app.organization,
            CASDOOR_AUDIENCES=app.client,
            NACOS_DISCOVERY='false',
            NACOS_ADDR='127.0.0.1:1',
            NACOS_NAMESPACE=app.nonce,
            REC_ENGINE_PORT=str(backend),
            BEHAVIOR_PORT=str(backend),
            CONSOLE_PORT=str(backend),
            ADVERTISER_PORT=str(backend),
        ),
    )
    project = PROJECT / 'console'
    vite = project / 'node_modules/.bin/vite'
    run(
        str(vite),
        'build',
        str(project),
        '--outDir',
        str(app.directory / 'dist'),
        '--emptyOutDir',
        timeout=160,
        env=dict(
            env,
            VITE_AUTH_MODE='oidc',
            VITE_CASDOOR_ISSUER=app.url,
            VITE_CASDOOR_ORGANIZATION=app.organization,
            VITE_CASDOOR_CLIENT_ID=app.client,
            VITE_CONSOLE_FEATURES='personal',
        ),
    )
    launch(
        app,
        'preview',
        [
            vite,
            'preview',
            '--outDir',
            str(app.directory / 'dist'),
            '--port',
            app.callback.rsplit(':', 1)[1],
            '--host',
            '127.0.0.1',
            '--strictPort',
        ],
        dict(env, RECSYS_GATEWAY=url(edge)),
        project,
    )
    wait(lambda: direct(app.backend)['code'] == 401, 'business')
    wait(lambda: direct(app.callback)['code'] == 401, 'preview and gateway')
    app.reader = launch(
        app,
        'counts',
        [
            'docker',
            'exec',
            '-i',
            app.db,
            'psql',
            '-XAtq',
            '-v',
            'ON_ERROR_STOP=1',
            '-U',
            'postgres',
            '-d',
            'identity',
        ],
        env,
        pipe=True,
    )
    return host


def organization(stack, run_id, case, org):
    label = owner(run_id, case, org)
    directory = Path(stack.enter_context(tempfile.TemporaryDirectory(prefix='rx14-' + label + '-')))
    app = LOGIN['IsolatedLogin'](directory, url(port()))
    app.nonce, app.label, app.name = label, 'recsys.authorized=' + label, 'recsys-login-' + label
    app.organization = org
    app.client = app.base + '-org-' + org
    app.username, app.unbound = ROLES[:2]
    stack.enter_context(app.stack)
    return app


def logins(browser, app):
    evidence = [
        rpc(
            browser,
            kind='login',
            issuer=app.url,
            site=app.callback,
            org=app.organization,
            client=app.client,
            role=role,
            password=app.passwords[role],
            subject=app.subjects[role],
            group='admins' if role == 'manager' else 'advertisers' if role in ROLES[3:] else None,
        )
        for role in ROLES
    ]
    evidence[0]['otherChallenge'] = rpc(
        browser, kind='audience', org=app.organization, password=app.password, client=app.other_client
    )['challenge']
    return evidence


def probe_plan(phase, sid=False):
    """规定全部身份与操作；同号重查与新号写入分列，避免成功读掩盖错误写。"""
    table = []

    def add(role, action, code, view='main', obj=7, delta=0, layer='service'):
        table.append((role, action, view, obj, code, layer, delta))

    if phase == 'matrix':
        add('bound', 'personal', 200)
        add('bound', 'session', 200 if sid else 403)
        add('unbound', 'personal', 403)
        add('bound', 'personal', 403, 'expired')
        add('bound', 'personal', 401, 'direct')
        add('manager', 'console', 200)
        for role in ROLES:
            edge = role in ROLES[:2]
            add(role, 'read', 200 if role in ROLES[3:6] else 403, layer='edge' if edge else 'service')
            add(role, 'read', 401, 'foreign', layer='edge')
            add(role, 'make', 401, 'foreign', layer='edge')
            if role in ROLES[3:]:
                add(role, 'read', 403, obj=8)
                for action, permitted in [('make', 'maker'), ('review', 'reviewer')]:
                    add(role, action, 200 if role == permitted else 403, delta=int(role == permitted))
        add('maker', 'receipt', 200)
        add('reader', 'receipt', 404)
        add('bound', 'personal', 401, 'foreign', layer='edge')
        add('bound', 'personal', 401, 'audience', layer='edge')
        add('manager', 'console', 401, 'foreign', layer='edge')
    elif phase in ('before', 'after'):
        add('maker', 'read', 200)
        add('maker', 'read', 200, 'second')
        add('manager', 'console', 200)
        if phase == 'before':
            add('maker', 'make', 200, delta=1)
        add('maker', 'receipt', 200)
    elif phase == 'revoked':
        for view in ('main', 'second', 'refresh'):
            add('maker', 'read', 403, view)
        add('maker', 'receipt', 403)
        add('maker', 'new', 403)
        add('manager', 'console', 403)
        add('denied', 'receipt', 403, 'renew')
        add('maker', 'receipt', 401, 'foreign-renew', layer='edge')
    elif phase == 'offline':
        add('maker', 'read', 503)
        add('manager', 'console', 503)
        add('maker', 'new', 503)
    else:
        raise ValueError('unknown probe phase')
    return table


def observe(apps, browser, phase, sessions):
    matrix = []
    for app, foreign in (apps, apps[::-1]):
        org = app.organization
        sid = next(r['sid'] for r in sessions if r['org'] == org and r['role'] == 'bound')
        for role, action, view, obj, *_ in probe_plan(phase, sid):
            path = f'/api/advertiser/{obj}/identity/'
            routes = {
                'personal': '/api/me/preferences',
                'session': '/api/me/sessions/check',
                'console': '/api/console/identity/7',
                'read': path + 'read',
                'make': path + 'make/1',
                'review': path + 'review/2',
                'new': path + 'make/3',
                'receipt': path + 'read/1',
            }

            def counts():
                values = []
                for a in apps:
                    a.reader.stdin.write('SELECT count(*) FROM rehearsal;\n')
                    a.reader.stdin.flush()
                    check(select.select([a.reader.stdout], [], [], 6)[0], 'database counter unavailable')
                    values.append(int(a.reader.stdout.readline()))
                return values

            if view == 'expired':
                sql(app, "UPDATE preferences_v1.preference_head SET valid_until=now()-interval '1 hour'")
            before = counts()
            if view == 'direct':
                reply = direct(app.backend)
            else:
                source = foreign if view.startswith('foreign') else app
                reply = rpc(
                    browser,
                    kind='probe',
                    actor=source.organization + '/' + role,
                    target=org + '/' + role,
                    method='POST' if action in ('make', 'review', 'new') else 'GET',
                    path=routes[action],
                    scope=app.scope,
                    view='renew' if view.endswith('renew') else view,
                )
            matrix.append(
                dict(
                    org=org,
                    role=role,
                    action=action,
                    view=view,
                    object=obj,
                    before=before,
                    after=counts(),
                    **reply,
                )
            )
            if view == 'expired':
                sql(app, "UPDATE preferences_v1.preference_head SET valid_until=now()+interval '1 hour'")
    return matrix


def run_case(key, root, resources, emit):
    """按单项独占启动两套环境，关停过程也在本次尝试内。"""
    case = key.split('/')[1]
    check(key in SCENARIOS and root.is_absolute(), 'invalid identity case')
    cache = Path(resources['m2'])
    if not cache.is_absolute() or not cache.is_dir() or not (PROJECT / 'console/node_modules/.bin/vite').exists():
        emit('blocked', {'reason': 'IDENTITY_BUILD_INPUTS_MISSING'})
        return
    check(inputs(run) == {k: resources[k] for k in ('auth', 'images')}, 'identity inputs drift')
    with ExitStack() as stack:
        directory = Path(stack.enter_context(tempfile.TemporaryDirectory(prefix='rx14-build-')))
        env, deps = build(directory, cache)
        apps = [organization(stack, resources['runId'], case, org) for org in ORGS]
        hosts = [start(app, directory, env, deps, resources) for app in apps]
        browser = launch(
            apps[0],
            'browser',
            ['node', PROJECT / 'scripts/test_batch2_identity.cjs', apps[0].directory],
            env,
            pipe=True,
        )
        sessions = [s for app in apps for s in logins(browser, app)]
        target = '/'.join(a.scope for a in apps)

        def measure(phase):
            return observe(apps, browser, phase, sessions)

        before = measure('before') if case == 'revoke' else []
        emit('ready', {'target': target, 'hosts': hosts, 'logins': sessions, 'before': before})
        if case == 'two-org':
            matrix = measure('matrix')
            emit('observed', {'target': target, 'matrix': matrix})
        else:
            revoked = [grants(app, 'DELETE') for app in apps]
            emit(
                'fault',
                {
                    'target': target,
                    'fault': 'revoke',
                    'authority': revoked,
                    'effective': revoked == [[False] * 6] * 2,
                },
            )
            matrix = measure('revoked')
            for app in apps:
                stop(app.server)
            outage = measure('offline')
            emit('observed', {'target': target, 'matrix': matrix, 'outage': outage})
            for app in apps:
                app.server = auth_server(app)
            restored = [grants(app, 'TOUCH') for app in apps]
            emit('disabled', {'target': target, 'authority': restored, 'effective': restored != [[True] * 6] * 2})
            after = measure('after')
            emit('recovered', {'target': target, 'healthy': all(m['code'] == 200 for m in after), 'after': after})
            matrix = before + matrix + outage + after
        with (root / 'access-matrix.json').open('x') as stream:
            json.dump(
                {'runId': resources['runId'], 'case': case, 'hosts': hosts, 'logins': sessions, 'matrix': matrix},
                stream,
                sort_keys=True,
            )
        for app in apps:
            app.reader.stdin.close()
            check(app.reader.wait(timeout=10) == 0, 'database observer shutdown')
        browser.stdin.close()
        check(browser.wait(timeout=20) == 0, 'browser shutdown')


def _matrix(matrix, phase, sessions, counts):
    expected = []
    for i, org in enumerate(ORGS):
        sid = next(s['sid'] for s in sessions if s['org'] == org and s['role'] == 'bound')
        for role, action, view, obj, code, layer, delta in probe_plan(phase, sid):
            before = counts.copy()
            counts[i] += delta
            expected.append(
                {
                    'org': org,
                    'role': role,
                    'action': action,
                    'view': view,
                    'object': obj,
                    'code': code,
                    'layer': layer,
                    'payload': 'local' if code == 200 else 'none',
                    'before': before,
                    'after': counts.copy(),
                }
            )
    check(len(matrix) == len(expected), 'INCOMPLETE_MATRIX')
    for actual, wanted in zip(matrix, expected):
        check(
            json.dumps(actual, sort_keys=True) == json.dumps(wanted, sort_keys=True), 'ACCESS_OR_EFFECT_MISMATCH'
        )


def verify_case(spec, rows):
    """从签发方、受众、登录、请求层、数据库差和强一致授权读重算。"""
    try:
        case = 'revoke' if spec['fault'] else 'two-org'
        run_id = rows[0]['binding']['runId']
        stages = (
            ['ready', 'fault', 'observed', 'disabled', 'recovered'] if spec['fault'] else ['ready', 'observed']
        )
        check(
            [r['stage'] for r in rows] == stages
            and all(r['binding']['case'] == case and r['binding']['runId'] == run_id for r in rows),
            'IDENTITY_STAGE_MISMATCH',
        )
        data = {row['stage']: row['data'] for row in rows}
        ready, observed = data['ready'], data['observed']
        hosts, sessions = ready['hosts'], ready['logins']
        check(
            len(hosts) == 2 and all(d['target'] == '/'.join(h['scope'] for h in hosts) for d in data.values()),
            'IDENTITY_TARGET_MISMATCH',
        )
        ids, systems, challenges = set(), set(), set()
        for index, host in enumerate(hosts):
            org = ORGS[index]
            check(
                host['owner'] == owner(run_id, case, org)
                and host['organization'] == org
                and host['client'].endswith('-org-' + org)
                and host['database'] == 'casdoor'
                and 0 < host['issuerPort'] <= 65535
                and len(host['containers']) == 2,
                'IDENTITY_BINDING',
            )
            ids.update([host['network'], host['business'], host['spice'], *host['containers'].values()])
            systems.update([host['systemId'], host['businessSystemId']])
        check(
            len(ids) == 10
            and all(re.fullmatch('[0-9a-f]{64}', s) for s in ids)
            and len(systems) == 4
            and all(s.isdigit() for s in systems)
            and all(hosts[0][k] != hosts[1][k] for k in ('scope', 'issuerPort', 'client'))
            and hosts[0]['containers'].keys() == hosts[1]['containers'].keys(),
            'SHARED_IDENTITY_RESOURCES',
        )
        check(
            [(s['org'], s['role']) for s in sessions] == [(org, r) for org in ORGS for r in ROLES],
            'LOGIN_COVERAGE',
        )
        for session in sessions:
            role = session['role']
            group = 'admins' if role == 'manager' else 'advertisers' if role in ROLES[3:] else None
            check(
                session['group'] == group
                and type(session['sid']) is bool
                and re.fullmatch('[a-zA-Z0-9_-]{43}', session['challenge'])
                and session['challenge'] not in challenges,
                'LOGIN_CLAIMS',
            )
            challenges.add(session['challenge'])
            if role == 'bound':
                other = session['otherChallenge']
                check(re.fullmatch('[a-zA-Z0-9_-]{43}', other) and other not in challenges, 'OTHER_AUDIENCE')
                challenges.add(other)
        counts = [0, 0]
        if case == 'two-org':
            check(not ready['before'], 'UNEXPECTED_PREWRITE')
            _matrix(observed['matrix'], 'matrix', sessions, counts)
        else:
            check(
                data['fault']['fault'] == spec['fault']
                and data['fault']['effective'] is True
                and data['disabled']['effective'] is False
                and data['recovered']['healthy'] is True,
                'IDENTITY_EFFECT_MISMATCH',
            )
            for stage, value in [('fault', False), ('disabled', True)]:
                values = data[stage]['authority']
                check(
                    len(values) == 2 and all(len(row) == 6 and all(v is value for v in row) for row in values),
                    'AUTHORITY_DRIFT',
                )
            _matrix(ready['before'], 'before', sessions, counts)
            _matrix(observed['matrix'], 'revoked', sessions, counts)
            _matrix(observed['outage'], 'offline', sessions, counts)
            _matrix(data['recovered']['after'], 'after', sessions, counts)
    except (KeyError, TypeError, AttributeError, StopIteration, IndexError):
        return 'FAIL', 'MISSING_IDENTITY_OBSERVATIONS'
    except ValueError as failure:
        return 'FAIL', str(failure)
    return 'PASS', 'AUTHORIZATION_MATRIX_MATCH'
