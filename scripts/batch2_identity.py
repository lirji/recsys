"""14 v1：真实双组织隔离签发方预备。业务登录、资源矩阵及即时撤权交由 cases-lab 接续。"""
from contextlib import ExitStack
from pathlib import Path
import json
import re
import runpy
import tempfile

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
    return dict(auth=COMMIT, images=ids)


def remaining(command, owners, volumes):
    """跨进程检查包括启动后尚未写入容器 ID 的中断。只读，不按名字删除。"""
    pending = []
    for owner in owners:
        if not re.fullmatch('[0-9a-f]{14}', owner):
            raise ValueError('隔离资源标签无效')
        for kind, flags in [('container', ['-a']), ('network', [])]:
            pending.extend(command('docker', kind, 'ls', '-q', '--no-trunc', *flags,
                                   '--filter', 'label=recsys.authorized=' + owner).splitlines())
    if volumes:
        pending.extend(sorted(set(volumes) & set(command('docker', 'volume', 'ls', '-q').splitlines())))
    return pending


def snapshot(command, app, expected):
    label = 'label=' + app.label
    network, = command('docker', 'network', 'ls', '-q', '--no-trunc', '--filter', label).splitlines()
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
    database, system_id = command('docker', 'exec', images[pg], 'psql', '-XAt', '-U', 'postgres',
        '-d', 'casdoor', '-c', 'SELECT current_database(),system_identifier FROM pg_control_system()').split('|')
    discovery = LOGIN['local'](app.url + '/.well-known/openid-configuration')
    if database != 'casdoor' or not system_id.isdigit() or not all(
            discovery[k].startswith(app.url + '/') for k in ('authorization_endpoint', 'token_endpoint', 'jwks_uri')):
        raise ValueError('身份库或签发端点不符')
    return dict(owner=app.nonce, client=app.client, organization=app.organization,
                network=network, containers=images, volumes=volumes, systemId=system_id,
                database=database, issuerPort=app.port, scope=app.scope)


def provision(command, expected, emit):
    """先持久化本批随机标签，再启动。退出沿用登录夹具的全 ID 与标签双核对。"""
    with ExitStack() as stack:
        for org in ('orgalpha', 'orgbeta'):
            directory = Path(stack.enter_context(tempfile.TemporaryDirectory(prefix='rx-id-')))
            app = LOGIN['IsolatedLogin'](directory, LOGIN['loopback'](LOGIN['free_port']()))
            app.organization = org
            app.client = app.base + '-org-' + org
            app.username = 'reviewer'
            emit('intent', dict(owner=app.nonce, organization=org))
            stack.enter_context(app.stack)
            app.start()
            emit('issuer', snapshot(command, app, expected))
        # 完成了真实发现和应用注册。未取得 PKCE 及服务端权限矩阵时不得出具登录通过证明。
        emit('blocked', dict(reason='ACCESS_MATRIX_REQUIRED'))
