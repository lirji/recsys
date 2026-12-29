#!/usr/bin/env python3
"""15 独占的 Casdoor 授权码、真实网关、个人交付与 Kafka/Seen 浏览器验收。只创建短期合成来源。"""
import argparse
import base64
import contextlib
import json
import os
from pathlib import Path
import re
import secrets
import signal
import socket
import subprocess
import tempfile
import time
import urllib.error
import urllib.request
import uuid

ROOT = Path(__file__).resolve().parent.parent
# 与 auth-platform/deploy/docker-compose.yml 的既有部署引用保持一致。禁止连接共享身份服务。
ISSUER_IMAGE = 'casbin/casdoor@sha256:1b479655bf51b1c630f2a3ea93ec1ef58388e1d5861173377269266ea321537e'
PG_IMAGE = 'postgres:16-alpine'


def run(*argv, stdin=None, timeout=90, env=None):
    result = subprocess.run(argv, input=stdin, timeout=timeout, capture_output=True, text=True, env=env)
    if result.returncode:
        raise RuntimeError(f'{argv[0]} {argv[1]} failed ({result.returncode})')
    return result.stdout.strip()


def free_port():
    with socket.socket() as s:
        s.bind(('127.0.0.1', 0))
        return s.getsockname()[1]


def loopback(port):
    return 'http://127.0.0.1:' + str(port)


def until(ready, seconds, stage):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        if ready():
            return
        time.sleep(0.35)
    raise RuntimeError('timeout waiting for ' + stage)


class Direct(urllib.request.HTTPRedirectHandler):
    """身份初始化只访问本次回环地址，禁止代理和重定向接触凭据。"""
    def redirect_request(self, *args):
        return None


def local(url, body=None, auth=None, timeout=4):
    if not re.fullmatch(r'http://127\.0\.0\.1:[1-9][0-9]{1,4}/[^#]*', url):
        raise RuntimeError('loopback required')
    headers = {'Content-Type': 'application/json'}
    if auth:
        headers['Authorization'] = auth
    client = urllib.request.build_opener(urllib.request.ProxyHandler({}), Direct)
    request = urllib.request.Request(url, json.dumps(body).encode() if body else None, headers)
    with client.open(request, timeout=timeout) as response:
        return json.load(response)


class IsolatedLogin:
    """与本机已有部署彻底隔离。资源须同时匹配 Docker ID 和本次运行标签才会清理。"""
    def __init__(self, directory, callback):
        self.directory = directory
        self.nonce = uuid.uuid4().hex[:14]
        self.label = 'recsys.authorized=' + self.nonce
        self.name = 'recsys-login-' + self.nonce
        self.base = 'personal' + self.nonce
        self.client = self.base + '-org-recsystest'
        self.organization = 'recsystest'
        self.callback = callback
        self.port = free_port()
        self.url = loopback(self.port)
        self.subject = str(uuid.uuid4())
        self.username = 'reviewer-' + self.nonce
        self.unbound = 'other-' + self.nonce
        self.unbound_password = 'Test_' + secrets.token_hex(16) + '4'
        self.password = 'Test_' + secrets.token_hex(16) + '4'
        self.scope = 'pilot-' + self.nonce
        self.token_key = secrets.token_urlsafe(48)
        self.stack = contextlib.ExitStack()

    def remove(self, kind, identifier):
        if kind == 'container':
            owner = run('docker', 'inspect', '--type', 'container', '--format',
                        '{{index .Config.Labels "recsys.authorized"}}', identifier)
        else:
            owner = run('docker', 'network', 'inspect', '--format', '{{index .Labels "recsys.authorized"}}', identifier)
        if owner != self.nonce:
            raise RuntimeError('isolated resource ownership mismatch')
        if kind == 'container':
            run('docker', 'stop', '-t', '5', identifier)
            run('docker', 'rm', '-v', identifier)
        else:
            run('docker', 'network', 'rm', identifier)

    def container(self, *args, env=None):
        key = run('docker', 'run', '--pull=never', '-d', '--label', self.label, '--network', self.name,
                  '--restart=no', *args, env=env)
        if not re.fullmatch('[0-9a-f]{64}', key):
            raise RuntimeError('unexpected Docker id')
        self.stack.callback(self.remove, 'container', key)
        return key

    def start(self):
        for image in (ISSUER_IMAGE, PG_IMAGE):
            run('docker', 'image', 'inspect', image, '--format', '{{.Id}}')
        # 仅使用小型、隔离的私有子网。默认地址池用尽时也不触碰其他项目网络。
        network = None
        for _ in range(5):
            subnet = f"10.{200 + secrets.randbelow(40)}.{secrets.randbelow(256)}.{16 * secrets.randbelow(16)}/28"
            created = subprocess.run(['docker', 'network', 'create', '--opt', 'com.docker.network.bridge.enable_ip_masquerade=false',
                                      '--subnet', subnet,
                                      '--label', self.label, self.name], text=True, capture_output=True, timeout=30)
            if created.returncode == 0:
                network = created.stdout.strip()
                break
            if 'overlap' not in created.stderr.lower():
                raise RuntimeError('cannot create dedicated login network')
        if not network:
            raise RuntimeError('cannot allocate isolated login subnet')
        self.stack.callback(self.remove, 'network', network)
        pw = secrets.token_hex(20)
        db = self.container('--network-alias', 'login-db', '-e', 'POSTGRES_PASSWORD', '-e', 'POSTGRES_DB=casdoor',
                            PG_IMAGE, env=dict(os.environ, POSTGRES_PASSWORD=pw))

        def database_ready():
            try:
                return 'accepting connections' in run('docker', 'exec', db, 'pg_isready', '-h', '127.0.0.1', '-U', 'postgres')
            except RuntimeError:
                return False

        until(database_ready, 60, 'new identity database')
        config = self.directory / 'app.conf'
        config.write_text(f'''appname = casdoor
httpport = 8000
runmode = prod
driverName = postgres
dataSourceName = "user=postgres password={pw} host=login-db port=5432 sslmode=disable dbname=casdoor"
dbName = casdoor
tableNamePrefix =
showSql = false
origin = "{self.url}"
originFrontend = "{self.url}"
isDemoMode = false
''')
        # 仅临时目录可见，容器内 Casdoor 以非 root 用户读取只读挂载。
        config.chmod(0o644)
        host = self.container('-p', '127.0.0.1:' + str(self.port) + ':8000',
                       '--mount', f'type=bind,src={config},dst=/conf/app.conf,readonly', ISSUER_IMAGE)

        published = run('docker', 'port', host, '8000/tcp')
        if published != '127.0.0.1:' + str(self.port):
            raise RuntimeError('unexpected OIDC port binding')

        def discover():
            try:
                return local(self.url + '/.well-known/openid-configuration').get('issuer') == self.url
            except (ValueError, OSError):
                return False

        until(discover, 75, 'isolated OIDC discovery')
        # 仅从上面新建的独占空库读取该实例的初始化管理应用，沿用 auth-platform 的隔离初始化流程。
        initial = json.loads(run('docker', 'exec', '-i', db, 'psql', '-XAt', '-q', '-v', 'ON_ERROR_STOP=1',
                                 '-U', 'postgres', '-d', 'casdoor', stdin="""
            SELECT json_build_object('id',client_id,'secret',client_secret)
              FROM application WHERE owner='admin' AND name='app-built-in';
        """))
        auth = 'Basic ' + base64.b64encode((initial['id'] + ':' + initial['secret']).encode()).decode()

        def register(kind, owner, name, **fields):
            reply = local(self.url + '/api/add-' + kind, dict(fields, owner=owner, name=name), auth)
            if reply.get('status') != 'ok' or not reply.get('data'):
                raise RuntimeError('rejected isolated ' + kind)

        register('organization', 'admin', self.organization, displayName='Recsys test',
                 passwordType='bcrypt', passwordOptions=['AtLeast8'], accountItems=[])
        register('application', 'admin', self.base, displayName='Recsys pilot', clientId=self.base,
                 organization='built-in', cert='cert-built-in', isShared=True, orgChoiceMode='Input',
                 clientSecret=secrets.token_hex(24), enablePassword=True, enableSignUp=False, enableSigninSession=False,
                 grantTypes=['authorization_code', 'refresh_token'], redirectUris=[self.callback + '/callback'],
                 signinMethods=[dict(name='Password', displayName='Password', rule='All')], providers=[],
                 expireInHours=1, refreshExpireInHours=2, tokenFormat='JWT', tokenSigningMethod='RS256')
        register('user', self.organization, self.username, id=self.subject, displayName='Recsys reviewer',
                 type='normal-user', password=self.password, isAdmin=False, signupApplication=self.base)
        register('user', self.organization, self.unbound, id=str(uuid.uuid4()), displayName='Other reviewer',
                 type='normal-user', password=self.unbound_password, isAdmin=False, signupApplication=self.base)
        print('Casdoor isolated discovery and provisioning ready', flush=True)
        return self


def processes(app, offline):
    """不继承用户的服务路由、登录、数据库和前端变量，避免隔离测试误触本机运行栈。"""
    directory = app.directory
    project = ROOT / 'console'
    vite = project / 'node_modules/.bin/vite'
    browser = project / 'node_modules/.bin/playwright'
    if not vite.exists() or not browser.exists():
        raise RuntimeError('install console dependencies and Chromium first')
    common = {key: value for key, value in os.environ.items() if key in (
        'HOME', 'TMPDIR', 'TMP', 'TEMP', 'PATH', 'USER', 'LANG', 'JAVA_HOME', 'DOCKER_HOST', 'DOCKER_CONFIG',
        'TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE', 'TESTCONTAINERS_HOST_OVERRIDE', 'PLAYWRIGHT_BROWSERS_PATH')}
    common.update(CASDOOR_ISSUER=app.url, CASDOOR_ORG=app.organization)
    discovery = local(app.url + '/.well-known/openid-configuration')
    jwks = discovery['jwks_uri']
    if not jwks.startswith(app.url + '/') or 'keys' not in local(jwks):
        raise RuntimeError('invalid keys for isolated issuer')
    for endpoint in ('authorization_endpoint', 'token_endpoint'):
        if not discovery[endpoint].startswith(app.url + '/'):
            raise RuntimeError('unexpected OIDC endpoint')
    server = dict(common, RECSYS_INTEGRATION_SCOPE=app.scope, RECSYS_PERSONAL_ENABLED='true',
                  RECSYS_PERSONAL_IMAGES_ENABLED='true',
                  RECSYS_INTERNAL_SECRET=app.token_key, RECSYS_PERSONAL_CLIENT_ID=app.client)
    frontend = dict(common, VITE_AUTH_MODE='oidc', VITE_CASDOOR_ISSUER=app.url, VITE_CASDOOR_CLIENT_ID=app.client,
                    VITE_CASDOOR_ORGANIZATION=app.organization, VITE_CONSOLE_FEATURES='personal,personal-search,personal-suggestions,personal-images')
    mvn = ['mvn', '-B', '-DuseFilter=true'] + (['-o'] if offline else [])

    def stop(proc):
        if proc.poll() is None:
            os.killpg(proc.pid, signal.SIGTERM)
            try:
                proc.wait(timeout=12)
            except subprocess.TimeoutExpired:
                os.killpg(proc.pid, signal.SIGKILL)
                proc.wait(timeout=10)

    def launch(name, args, env, cwd=ROOT):
        # 输出保存在临时私有目录，避免把回调地址、会话细节或临时凭据打进公共日志。
        with (directory / (name + '.log')).open('wb') as log:
            proc = subprocess.Popen(args, env=env, cwd=cwd, stdin=subprocess.DEVNULL, stdout=log,
                                    stderr=subprocess.STDOUT, start_new_session=True)
        app.stack.callback(stop, proc)
        return proc

    def done(proc, seconds, name):
        if proc.wait(timeout=seconds):
            raise RuntimeError(name + ' failed')

    def alive(proc, name):
        if proc.poll() is not None:
            raise RuntimeError(name + ' stopped early')
        return True

    gateway_port = free_port()
    gateway_url = loopback(gateway_port)
    build = launch('build', [vite, 'build', '--outDir', str(directory / 'dist'), '--emptyOutDir'], frontend, project)
    done(launch('package', mvn + ['-pl', 'recsys-gateway', '-am', 'package', '-DskipTests'], common), 360, 'gateway build')
    jars = list(ROOT.glob('recsys-gateway/target/recsys-gateway-*[0-9T].jar'))
    if len(jars) != 1:
        raise RuntimeError('expected one gateway artifact')
    test = launch('services', mvn + ['-pl', 'recsys-behavior', '-am', 'test', '-Dtest=AuthorizedBrowserFlowIT',
                  '-Dsurefire.failIfNoSpecifiedTests=false', '-Drecsys.personal.browser=true'],
                  dict(server, RX_DIR=str(directory), RX_SUBJECT=app.subject))
    done(build, 180, 'console build')
    preview = launch('preview', [vite, 'preview', '--outDir', str(directory / 'dist'), '--port',
                     app.callback.rsplit(':', 1)[1], '--host', '127.0.0.1', '--strictPort'],
                     dict(common, RECSYS_GATEWAY=gateway_url), project)
    ports = directory / 'ports.json'
    until(lambda: alive(test, 'test services') and ports.exists(), 460, 'two signed endpoints')
    bindings = json.loads(ports.read_text())
    edge = launch('gateway', ['java', '-Duser.home=' + str(directory), '-jar', jars[0], '--spring.profiles.active=static',
                  '--server.address=127.0.0.1', '--server.port=' + str(gateway_port),
                  '--spring.cloud.nacos.config.enabled=false', '--spring.cloud.nacos.discovery.enabled=false',
                  '--spring.cloud.nacos.config.import-check.enabled=false', '--management.tracing.enabled=false'],
                  dict(server, RECSYS_EDGE_CASDOOR='true', CASDOOR_JWKS=jwks, CASDOOR_AUDIENCES=app.client,
                       REC_ENGINE_PORT=str(bindings['engine']), BEHAVIOR_PORT=str(bindings['behavior']),
                       ADVERTISER_PORT='1', CONSOLE_PORT='1', NACOS_DISCOVERY='false',
                       NACOS_ADDR='127.0.0.1:1', NACOS_NAMESPACE=app.nonce))

    def ready():
        alive(edge, 'gateway')
        alive(preview, 'preview')
        alive(test, 'test services')
        try:
            local(gateway_url + '/api/me/preferences', timeout=1)
        except urllib.error.HTTPError as error:
            if error.code != 401:
                raise RuntimeError('unexpected unauthenticated gateway response ' + str(error.code))
            return True
        except OSError:
            return False
        raise RuntimeError('gateway did not enforce login')

    until(ready, 80, 'gateway')

    # 构建与容器启动可能耗时数分钟。浏览器开始前再次核对同一发现文档，避免把身份服务离线误报为页面问题。
    def login_ready():
        try:
            current = local(app.url + '/.well-known/openid-configuration', timeout=3)
        except (ValueError, OSError):
            return False
        if any(current.get(k) != discovery[k] for k in ('issuer', 'authorization_endpoint', 'token_endpoint', 'jwks_uri')):
            raise RuntimeError('discovery changed during build')
        return True

    until(login_ready, 75, 'isolated issuer after build')
    print('Signed engine, behavior and gateway ready', flush=True)
    ui = launch('playwright', [browser, 'test', '--config=playwright.authorized.config.ts'],
                dict(common, RX_DIR=str(directory), RX_LOGIN=app.username, RX_PASS=app.password, RX_SUBJECT=app.subject,
                     RX_OTHER=app.unbound, RX_OTHER_PASS=app.unbound_password, RX_APP=app.callback), project)
    if ui.wait(timeout=115):
        (directory / 'failed').touch()
        stage = directory / 'stage'
        label = stage.read_text() if stage.exists() else 'launch'
        if not re.fullmatch(r'[a-z0-9-]{1,32}', label):
            label = 'unknown'
        raise RuntimeError('browser failed around ' + label)
    done(test, 120, 'database, Kafka and Seen verification')
    if not (directory / 'verified').is_file():
        raise RuntimeError('verification did not run')
    print('PASS: PKCE, signed feed and text+image search, visible, click, retry, revoke, PostgreSQL, Kafka duplicate and Seen restart')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--offline', action='store_true', help='使用本地 Maven 缓存')
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix='recsys-authorized-') as tmp:
        app = IsolatedLogin(Path(tmp), loopback(free_port()))
        with app.stack:
            app.start()
            processes(app, args.offline)


if __name__ == '__main__':
    main()
