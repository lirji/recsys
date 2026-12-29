"""从项目记录复建独占授权验收环境。只读相邻源码库，不启动共享服务。"""
import argparse
import os
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory

ROOT = Path(__file__).resolve().parents[1]
# 与 ER-S14_RESULT.md 的两个不可变输入一致，禁止隐式使用工作区快照。
COMMIT = '763ca23e0f0cc521b5f605375ab999198cf001db'
IMAGE = 'sha256:aa96009a0477f8a759149823407d47ad16d1a74390bae3102b3b0b7143502764'
TAG = 'authzed/spicedb:v1.56.2'


def source_path():
    """从主仓库而非临时工作树定位同级 auth-platform。"""
    common = subprocess.check_output(
        ['git', 'rev-parse', '--path-format=absolute', '--git-common-dir'], cwd=ROOT, text=True)
    return Path(common.strip()).parent.parent / 'auth-platform'


def run(*args, cwd=ROOT, env=None, **options):
    subprocess.run(args, cwd=cwd, env=env, check=True, **options)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--source', type=Path)
    parser.add_argument('--suite', choices=['all', 'console', 'click-conversion', 'reconciliation'],
                        default='all')
    args = parser.parse_args()
    source = args.source or source_path()
    image = subprocess.check_output(['docker', 'image', 'inspect', '--format', '{{.Id}}', TAG],
                                    text=True).strip()
    if image != IMAGE:
        raise SystemExit('本地 SpiceDB 版本与验收基线不同，停止执行')
    env = dict(os.environ)
    for key in ('PYTHONOPTIMIZE', 'GEMINI_API_KEY', 'SPICEDB_HTTP', 'SPICEDB_KEY',
                'AUTHZ_SERVER_TOKEN', 'AUTHZ_SERVER_SECURITY_ENABLED'):
        env.pop(key, None)
    with TemporaryDirectory(prefix='recsys-authz-') as temp:
        work = Path(temp)
        archive = work / 'auth.tar'
        run('git', '-C', source.resolve(), 'archive', '-o', archive, COMMIT)
        run('tar', '-xf', archive, '-C', work)
        run('mvn', '-o', '-B', '-pl', 'auth-platform-server', '-am', 'package',
            '-DskipTests', cwd=work, env=env)
        jar = work / 'auth-platform-server/target/auth-platform-server-0.1.0-SNAPSHOT.jar'
        schema = work / 'auth-platform-core/src/main/resources/schemas/recsys.zed'
        if not jar.is_file() or not schema.is_file():
            raise SystemExit('锁定源码未生成预期授权服务和权限定义')
        env.update(ACTIONS_AUTHZ_SERVER_JAR=str(jar), ACTIONS_AUTHZ_SCHEMA=str(schema),
                   ACTIONS_SPICEDB_IMAGE=IMAGE)
        # 串行使用同一 Maven 输出目录，避免重编译时其他测试缺少生成类。
        if args.suite in ('console', 'all'):
            run('mvn', '-o', '-B', '-pl', 'recsys-advertiser', '-am', 'test-compile',
                'dependency:build-classpath', '-Dmdep.outputFile=target/catalog-deps.txt',
                '-DincludeScope=test', env=env)
            target = ROOT / 'recsys-advertiser/target'
            deps = (target / 'catalog-deps.txt').read_text().strip()
            (target / 'catalog-test-classpath.txt').write_text(os.pathsep.join(
                [str(target / 'test-classes'), str(target / 'classes'), deps]))
            run(sys.executable, 'scripts/test-catalog-authz.py', '--server-jar', jar,
                '--schema', schema, '--spicedb-image', TAG, '--scenario', 'console-resources', env=env)
        for suite in ('click-conversion', 'reconciliation'):
            if args.suite in (suite, 'all'):
                run(sys.executable, f'scripts/test-{suite}-authz.py', env=env)


if __name__ == '__main__':
    main()
