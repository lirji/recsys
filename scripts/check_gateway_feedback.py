"""复用独占 Casdoor，浏览器只登录本轮临时普通用户。"""
import json
import os
from pathlib import Path
import runpy
import subprocess

ROOT = Path(__file__).resolve().parents[1]


def run_feedback(command, env, behavior, temp):
    auth = runpy.run_path(str(ROOT / 'scripts/test-authorized-flow.py'))
    origin = auth['loopback'](auth['free_port']())
    app = auth['IsolatedLogin'](temp, origin)
    console = ROOT / 'console'
    vite = console / 'node_modules/.bin/vite'
    if not vite.is_file() or not (console / 'node_modules/playwright').is_dir():
        raise RuntimeError('需要 console 的 Vite、Playwright 和 Chromium')
    with app.stack:
        app.start()
        metadata = auth['local'](app.url + '/.well-known/openid-configuration')
        if not metadata['jwks_uri'].startswith(app.url + '/'):
            raise RuntimeError('隔离签名地址不一致')
        clean = {k: os.environ[k] for k in ('HOME', 'PATH', 'TMPDIR', 'LANG') if k in os.environ}
        build = dict(clean, VITE_AUTH_MODE='oidc', VITE_CASDOOR_ISSUER=app.url,
                     VITE_CASDOOR_CLIENT_ID=app.client, VITE_CASDOOR_ORGANIZATION=app.organization)
        subprocess.run([vite, 'build', '--outDir', temp / 'dist'], cwd=console, env=build,
                       check=True, timeout=180, stdout=subprocess.DEVNULL)
        # 只提供登录静态页；验证请求由浏览器测试直接发送到 Java 本轮启动的回环网关。
        preview = subprocess.Popen([vite, 'preview', '--outDir', temp / 'dist', '--host', '127.0.0.1',
                                    '--strictPort', '--port', origin.rsplit(':', 1)[1]], cwd=console,
                                   env=dict(clean, CONSOLE_ISOLATED='true'), stdout=subprocess.DEVNULL)
        try:
            # 用户凭据只在私有临时目录传给 Chromium 驱动，禁止写入 Maven 参数、日志和测试报告。
            account = temp / 'login.json'
            with account.open('x') as file:
                account.chmod(0o600)
                json.dump(dict(login=app.username, password=app.password, subject=app.subject,
                               issuer=app.url, org=app.organization, origin=origin), file)
            env.update(PROBE_LOGIN_FILE=str(account), PROBE_BEHAVIOR_JAR=str(behavior),
                       CASDOOR_ISSUER=app.url, CASDOOR_ORG=app.organization, CASDOOR_AUDIENCES=app.client,
                       CASDOOR_JWKS=metadata['jwks_uri'])
            subprocess.run([*command, '-Dprobe.feedback=true'], check=True, env=env, cwd=ROOT)
            if preview.poll() is not None:
                raise RuntimeError('隔离登录页提前停止')
        finally:
            preview.terminate()
            try:
                preview.wait(timeout=10)
            except subprocess.TimeoutExpired:
                preview.kill()
                preview.wait()
