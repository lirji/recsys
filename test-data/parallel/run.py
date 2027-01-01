"""一条命令生成样本，并可在独占、无端口的 PostgreSQL 沙箱中复验。"""

import argparse
import json
import os
import secrets
import shutil
import subprocess
import tempfile
import time
import zipfile
from contextlib import contextmanager
from pathlib import Path

from fixtures import COLUMNS, generate

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
DB_IMAGE = 'pgvector/pgvector:0.8.6-pg16-trixie'
JAVA_IMAGE = 'eclipse-temurin:21-jre'
SCHEMAS = ('recsys-offline/sql/01_schema.sql', 'recsys-offline/sql/02_ad_schema.sql',
           'recsys-content/src/main/resources/db/search/V001__aliases.sql')
PSQL = ['psql', '-X', '-qAt', '-v', 'ON_ERROR_STOP=1', '-U', 'postgres', '-d', 'parallel_fixture']


def export(data, out):
    """只创建新目录或复用内容完全相同的旧目录，禁止覆盖其他任务和部分导出。"""
    if out.is_symlink():
        raise ValueError(f'禁止符号链接 {out}')
    if not out.exists():
        out.mkdir(parents=True, mode=0o700)
        for file in data.iterdir():
            with (out/file.name).open('xb') as target:
                target.write(file.read_bytes())
    if not out.is_dir() or {p.name for p in out.iterdir()} != {p.name for p in data.iterdir()}:
        raise ValueError(f'目录存在非本批文件或缺少文件 {out}')
    for file in data.iterdir():
        target = out/file.name
        if target.is_symlink() or not target.is_file() or file.read_bytes() != target.read_bytes():
            raise ValueError(f'拒绝覆盖已有内容 {target}')


def docker(*args, **kwargs):
    return subprocess.run(['docker', *args], check=True, timeout=120,
                          stdout=subprocess.PIPE, **kwargs).stdout.decode().strip()


@contextmanager
def sandbox():
    """只允许本机 Docker。每次启动独占无外网的实例，无端口、无宿主目录、数据在内存。"""
    if (os.getenv('DOCKER_HOST') or
            not docker('context', 'inspect', '--format', '{{.Endpoints.docker.Host}}').startswith('unix://')):
        raise RuntimeError('请切换本机 Unix socket Docker context 并移除 DOCKER_HOST 覆盖')
    label = 'recsys.parallel'
    token = secrets.token_hex(10)
    env = dict(os.environ, POSTGRES_PASSWORD=secrets.token_urlsafe(24))
    name = 'recsys-parallel-'+token
    cid = docker('run', '-d', '--rm', '--pull=never', '--name', name, '--label', label+'='+token,
                 '--network', 'none', '--tmpfs', '/var/lib/postgresql/data:rw,size=512m',
                 '-e', 'POSTGRES_PASSWORD', '-e', 'POSTGRES_DB=parallel_fixture', DB_IMAGE, env=env)
    print(f'SANDBOX {name} {cid}', flush=True)
    try:
        info = json.loads(docker('inspect', '--type', 'container', cid))[0]
        if (info['Id'] != cid or info['Config']['Labels'].get(label) != token
                or info['HostConfig']['NetworkMode'] != 'none'
                or '/var/lib/postgresql/data' not in info['HostConfig']['Tmpfs']):
            raise RuntimeError('未确认容器归属与隔离')
        for _ in range(75):
            ready = subprocess.run(['docker', 'exec', cid, 'pg_isready', '-h', '127.0.0.1',
                                    '-d', 'parallel_fixture', '-U', 'postgres'],
                                   stdout=subprocess.DEVNULL, timeout=10)
            if not ready.returncode:
                yield cid, env
                return
            time.sleep(.4)
        raise RuntimeError('PostgreSQL 启动超时')
    finally:
        # 仅按本次 docker run 返回的完整 ID 和随机标记退出，绝不按名称或前缀清理。
        if docker('inspect', '--format', '{{index .Config.Labels "recsys.parallel"}}', cid) == token:
            docker('stop', '-t', '4', cid)


def sql(cid, script, conflict=False):
    cmd = ['docker', 'exec', '-i', cid, *PSQL]
    result = subprocess.run(cmd, input=script, capture_output=True, timeout=120)
    errors = result.stderr.decode()
    if conflict:
        if result.returncode != 3 or 'batch conflict item' not in errors:
            raise RuntimeError('未拦截同编号异内容 '+errors)
    elif result.returncode:
        raise RuntimeError(errors)
    return result.stdout.decode().strip()


def load_sql(data):
    """按真实列类型比较完整多重集，整批为空才插入。重放时连缺行或额外行也拒绝。"""
    staging = bytearray()
    commands = ['DO $$ DECLARE fresh boolean := NOT EXISTS(SELECT 1 FROM item); BEGIN']
    for table, columns in COLUMNS.items():
        stage = 'incoming_'+table
        ddl = (f'CREATE TEMP TABLE {stage} AS SELECT {columns} FROM {table} WITH NO DATA;\n'
               f'COPY {stage} FROM STDIN WITH (FORMAT CSV, HEADER MATCH);\n')
        staging.extend(ddl.encode())
        staging.extend((data/(table+'.csv')).read_bytes())
        staging.extend(b'\\.\n')
        commands.append(f"""
            IF fresh AND NOT EXISTS (SELECT 1 FROM {table}) THEN
                INSERT INTO {table} ({columns}) SELECT * FROM {stage};
            ELSIF fresh OR EXISTS (
                (SELECT {columns} FROM {table} EXCEPT ALL SELECT * FROM {stage})
                UNION ALL (SELECT * FROM {stage} EXCEPT ALL SELECT {columns} FROM {table})
            ) THEN RAISE EXCEPTION 'batch conflict {table}';
            END IF;""")
    # 所有依赖核对后再推进 serial / identity，重放不改序列。
    commands.append('IF fresh THEN')
    for table in ('user_behavior', 'advertiser', 'ad', 'bidword', 'ad_creative', 'ad_contract', 'ad_event'):
        key = COLUMNS[table].split(',')[0]
        commands.append(f"PERFORM setval(pg_get_serial_sequence('{table}','{key}'),max({key})) FROM {table};")
    commands.append('END IF; END $$;\nCOMMIT;')
    return bytes(staging)+'\n'.join(commands).encode()


def verify_pg(data, manifest, mappers, inspect):
    with sandbox() as (cid, env):
        sql(cid, b'\n'.join((ROOT/schema).read_bytes() for schema in SCHEMAS))
        script = load_sql(data)
        sql(cid, b'BEGIN;\n'+script)
        sql(cid, b'BEGIN;\n'+script)
        sql(cid, b"BEGIN;\nUPDATE item SET title='collision' WHERE item_id=73000001;\n"+script, True)
        sql(cid, (HERE/'checks.sql').read_bytes())
        counts = sql(cid, ' UNION ALL '.join(f"SELECT '{name}', count(*) FROM {name}"
                                           for name in COLUMNS).encode())
        actual = {name: int(n) for name, n in (line.split('|') for line in counts.splitlines())}
        if actual != manifest['rows']:
            raise RuntimeError(f'导入行数与清单不符 {actual}')
        print('DATA_VERIFY  首次导入、幂等重放、冲突回滚、数据关系通过', flush=True)
        if mappers:
            verify_mappers(cid, env)
        if inspect:
            subprocess.run(['docker', 'exec', '-it', cid, *PSQL], check=True)


def verify_mappers(cid, env):
    """用已构建的 offline 包及广告模块编译探针，测试进程只能访问临时库的 loopback。"""
    def jar(module):
        jars = list((ROOT/module/'target').glob(module+'-[0-9]*.jar'))
        if len(jars) != 1:
            raise RuntimeError('需要按 README 构建唯一的 '+module+' JAR')
        return jars[0]

    with tempfile.TemporaryDirectory(prefix='recsys-probe-') as tmp:
        path = Path(tmp).resolve()
        with zipfile.ZipFile(jar('recsys-offline')) as archive:
            for entry in archive.namelist():
                if entry.startswith(('BOOT-INF/classes/', 'BOOT-INF/lib/')):
                    archive.extract(entry, path)
        boot = path/'BOOT-INF'
        shutil.copy(jar('recsys-ad'), boot/'lib')
        cp = os.pathsep.join([str(boot/'classes'), str(boot/'lib'/'*')])
        subprocess.run(['javac', '-proc:none', '-encoding', 'UTF-8', '--release', '21',
                        '-cp', cp, '-d', boot/'classes', HERE/'MapperProbe.java'], check=True)
        print(docker('run', '--rm', '--pull=never', '--name', 'recsys-parallel-probe-'+cid[:12],
                     '--label', 'recsys.parallel.probe='+cid, '--network', 'container:'+cid,
                     '--mount', f'type=bind,src={boot},dst=/probe,readonly',
                     '-e', 'POSTGRES_PASSWORD', '--entrypoint', 'java', JAVA_IMAGE,
                     '-cp', '/probe/classes:/probe/lib/*', 'MapperProbe', env=env))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path, help='新建输出目录，已存在时必须完全相同')
    parser.add_argument('--verify', action='store_true', help='真实项目迁移、重放与冲突回滚')
    parser.add_argument('--mappers', action='store_true', help='含 --verify 并执行只读 Java Mapper')
    parser.add_argument('--inspect', action='store_true', help='含 --verify 并进入临时 psql，退出即清理')
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix='recsys-parallel-') as tmp:
        data = Path(tmp)
        manifest = generate(data)
        for name in ('manifest.json', 'requests.json'):
            if (HERE/name).read_bytes() != (data/name).read_bytes():
                raise ValueError(f'生成结果偏离冻结样本 {name}')
        if args.output:
            export(data, args.output)
        print(f"FIXTURES {manifest['total_pg_rows']} rows, {len(COLUMNS)} tables",
              args.output or '(temporary)', flush=True)
        # 仅把本进程新生成的字节提供给 COPY，不信任已有目录中的 SQL/输入。
        if args.verify or args.mappers or args.inspect:
            verify_pg(data, manifest, args.mappers, args.inspect)


if __name__ == '__main__':
    main()
