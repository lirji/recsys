"""08 隔离后台。每个进程使用独立的源码副本和 target，停止标记只影响当前窗口。"""
from pathlib import Path
import os
import shutil
import signal
import subprocess
import sys
import time

ROOT = Path(__file__).resolve().parents[1]


def snapshot(dst, modules):
    dst.mkdir(mode=0o700)
    shutil.copy2(ROOT / 'pom.xml', dst)
    # -am 会运行父 POM 的 install-file，必须携带仓库内固定的 SDK 文件。
    shutil.copytree(ROOT / 'libs/authz', dst / 'libs/authz')
    for pom in ROOT.glob('*/pom.xml'):
        module = dst / pom.parent.name
        module.mkdir()
        shutil.copy2(pom, module)
        if (modules is None or module.name in modules) and (pom.parent / 'src').is_dir():
            shutil.copytree(pom.parent / 'src', module / 'src', symlinks=True)


def launch(root, folder, args, cycle):
    with (root / f'{folder}-{cycle}.log').open('xb') as log:
        return subprocess.Popen(['nice', '-n', '10', 'mvn', '-o', '-B', *args], cwd=root / folder, stdin=subprocess.DEVNULL,
                                stdout=log, stderr=subprocess.STDOUT, start_new_session=True)


def halt(proc):
    if proc is None or proc.poll() is not None:
        return
    os.killpg(proc.pid, signal.SIGTERM)
    try:
        proc.wait(12)
    except subprocess.TimeoutExpired:
        os.killpg(proc.pid, signal.SIGKILL)
        proc.wait(5)


def run(root):
    os.umask(0o077)
    os.environ.pop('GEMINI_API_KEY', None)
    os.environ['JAVA_TOOL_OPTIONS'] = '-XX:ActiveProcessorCount=2 -Xmx768m'
    stop = root / 'stop'
    modules = ['recsys-common', 'recsys-persistence', 'recsys-recall']
    snapshot(root / 'compile', modules)
    snapshot(root / 'offline', None)
    builder = features = None
    cycle = 0
    limit = time.monotonic() + 600
    try:
        features = launch(root, 'offline', ['-pl', 'recsys-offline', '-am', 'test',
                          '-Dsurefire.failIfNoSpecifiedTests=false', '-Dtest=FeatureLoadProbe#continuous',
                          f'-Dbatch2.activity={root}'], 1)
        while not stop.exists():
            if features.poll() is not None or time.monotonic() > limit:
                raise RuntimeError('后台特征任务提前退出或窗口超时')
            if builder is None or builder.poll() is not None:
                if builder is not None and builder.returncode:
                    raise RuntimeError('后台编译失败')
                cycle += 1
                builder = launch(root, 'compile', ['-pl', ','.join(modules), 'clean', 'test-compile'], cycle)
            with (root / 'builds.log').open('a') as log:
                print(time.time_ns() // 1000000, cycle, builder.pid, file=log)
            time.sleep(0.5)
        if builder is None or builder.wait(60) or features.wait(90):
            raise RuntimeError('后台任务未成功收尾')
    finally:
        stop.touch(exist_ok=True)
        halt(builder)
        halt(features)


if __name__ == '__main__':
    run(Path(sys.argv[1]).resolve(strict=True))
