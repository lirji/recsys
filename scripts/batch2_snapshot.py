"""13 独占 PG 站点、备份、回放和写者核验。固定域钩子负责业务真值及外部投影。"""

import importlib
import importlib.util
import json
import os
import re
import secrets
import signal
import socket
import subprocess
import tempfile
import time
import uuid
from contextlib import ExitStack
from hashlib import sha256
from pathlib import Path

from recovery_evidence import FAULTS, check, index, natural

MODULES = {
    'billing': 'batch2_trade',
    'catalog': 'batch2_catalog',
    'natural': 'batch2_personal',
    'seen': 'batch2_feedback',
    'features': 'batch2_windows',
}
# 其他域可能启动 Flink 等慢宿主。有效待结资格最后签发，恢复后优先续办。
SEED_ORDER = tuple(d for d in MODULES if d != 'billing') + ('billing',)
REPLAY_ORDER = ('billing',) + SEED_ORDER[:-1]
BILLING_TTL_MS = 300_000
EXTRA = {'billing': ('23/', '45/'), 'natural': ('35/', '41/')}
STEPS = ('inventory', 'fence', 'restore', 'resume', 'recheck')
REQUIRED = {
    'billing': {'before_send', 'after_ack', 'lost_response', 'midnight'},
    'catalog': {'shard_pause'},
    'natural': {'old_client'},
    'seen': {'before_offset', 'redis_loss'},
    'features': {'flink_restart'},
}
VERSIONS = {
    'oldImage',
    'newImage',
    'oldClient',
    'newClient',
    'eventVersion',
    'configVersion',
    'keyVersion',
    'migration',
    'flinkCheckpoint',
}


def hooks():
    result = {}
    for domain, module in MODULES.items():
        spec = importlib.util.find_spec(module)
        if spec and Path(spec.origin).resolve() == Path(__file__).with_name(module + '.py').resolve():
            callback = getattr(importlib.import_module(module), 'recovery_step', None)
            if callable(callback):
                result[domain] = callback
    return result


def now():
    return time.time_ns() // 10**6


class BillingQualificationExpired(ValueError):
    """已进实测，过期按失败记录，不能退回前置缺失。"""


def check_billing_window(start, seed, at):
    # 旧宿主没有返回有效组最早到期时间，保守地把编译和启动耗时计入有效期。
    # 故意到期释放的短报价不属于有效待结组。禁止在恢复时刷新资格。
    end = natural(seed.get('expiresAtMs', start + BILLING_TTL_MS))
    check(0 < natural(start) <= natural(at) and end <= at + BILLING_TTL_MS, 'billing_clock')
    if at >= end:
        raise BillingQualificationExpired('billing_qualification_expired')
    return end


def replay_billing(record, callback, ctx):
    """只对第一次续办的有效组检查时间窗，失效后禁止触发该组的扣费。"""
    seed = record['inventory']['billing']['seed']
    start = record['billingSeedMs']
    record['billingReplayMs'] = now()
    check_billing_window(start, seed, record['billingReplayMs'])
    try:
        return callback('replay', ctx)
    finally:
        # 即使宿主在窗口内启动后中断，也要保留过期原因。
        record['billingCompletedMs'] = now()
        check_billing_window(start, seed, record['billingCompletedMs'])


def canonical(value):
    return json.dumps(value, sort_keys=True, separators=(',', ':'), ensure_ascii=False, allow_nan=False).encode()


def checksum(value):
    return sha256(canonical(value)).hexdigest()


def file_hash(path):
    check(path.is_file() and not path.is_symlink() and path.stat().st_size > 0, 'empty_backup')
    import hashlib

    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def fingerprint(rows):
    ordered = index(rows, 'key')
    for row in rows:
        check(set(row) == {'key', 'fields'} and isinstance(row['fields'], dict) and row['fields'], 'empty_state')
    return checksum([ordered[k] for k in sorted(ordered)])


def refs(values):
    check(
        isinstance(values, dict)
        and values
        and all(re.fullmatch('[0-9a-f]{64}', value) for value in values.values()),
        'bad_digest',
    )
    return values


def validate_inputs(seed, delta, domain, extended):
    fingerprint(seed['expected'])
    fingerprint(delta['expected'])
    if extended:
        for prefix in EXTRA.get(domain, ()):
            check(any(row['key'].startswith(prefix) for row in delta['expected']), 'extension_missing')
    versions = refs(seed['refs'])
    check({'migration', 'configVersion'} <= set(versions), 'missing_migration')
    if domain == 'natural':
        check(
            VERSIONS - {'flinkCheckpoint'} <= set(versions)
            and versions['oldImage'] != versions['newImage']
            and versions['oldClient'] != versions['newClient'],
            'same_version',
        )
    if domain == 'features':
        check('flinkCheckpoint' in versions, 'no_checkpoint')
    check(set(refs(delta['watermarks'])) == {'revocation', 'deletion'}, 'watermarks')
    check(type(seed['offsets']) is list, 'offset_list')
    if seed['offsets'] or domain in ('features', 'seen'):
        index(seed['offsets'], 'cluster', 'topic', 'group', 'partition')
        for row in seed['offsets']:
            natural(row['next'])
    index(delta['commits'], 'commitId')
    prev = 0
    for row in delta['commits']:
        check(prev <= natural(row['atMs']) and row['atMs'] > 0, 'commit_order')
        prev = row['atMs']


def validate_faults(domain, observations):
    faults = index(observations, 'name')
    check(REQUIRED[domain] <= {key for (key,) in faults} <= FAULTS, 'domain_faults')
    for fault in observations:
        prev = 0
        for field in ('trigger', 'observed', 'disabled', 'recovered'):
            event = fault[field]
            check(
                type(event) is dict and len(event) > 1 and 0 < natural(event['atMs']) and event['atMs'] >= prev,
                'fault_order',
            )
            prev = event['atMs']


def psql(pg, statement, expected=True):
    check(pg['PGHOST'] == '127.0.0.1' and pg['PGPORT'].isdigit(), 'not_private')
    proc = subprocess.run(
        ['psql', '-XAtq', '-v', 'ON_ERROR_STOP=1'],
        env=dict(pg, PATH=os.environ['PATH'], PGCONNECT_TIMEOUT='3'),
        input=statement,
        text=True,
        capture_output=True,
        check=False,
        timeout=45,
    )
    if expected:
        check(proc.returncode == 0, 'private_statement_failed')
        return proc.stdout.strip()
    return proc.returncode, proc.stderr


def stop(proc):
    if proc.poll() is None:
        proc.send_signal(signal.SIGINT)
        try:
            proc.wait(timeout=15)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.wait(timeout=5)


class Cluster:
    """每个站点创建自己的数据目录和密码，目录和端口不接受计划输入。"""

    def __init__(self, stack, root):
        root.mkdir(mode=0o700)
        home = Path(stack.enter_context(tempfile.TemporaryDirectory(dir=root)))
        env = {'PATH': os.environ['PATH'], 'HOME': str(home), 'LC_ALL': 'C'}
        password = secrets.token_hex(24)
        pw = home / 'password'
        pw.write_text(password)
        data = home / 'db'
        subprocess.run(
            ['initdb', '-D', data, '-U', 'postgres', '-E', 'UTF8', '-A', 'scram-sha-256', '--pwfile=' + str(pw)],
            env=env,
            check=True,
            capture_output=True,
            timeout=90,
        )
        pw.unlink()
        with socket.socket() as sock:
            sock.bind(('127.0.0.1', 0))
            port = str(sock.getsockname()[1])
        self.admin = {
            'PGHOST': '127.0.0.1',
            'PGPORT': port,
            'PGDATABASE': 'postgres',
            'PGUSER': 'postgres',
            'PGPASSWORD': password,
        }
        with (root / 'pg.log').open('xb') as log:
            self.proc = subprocess.Popen(
                ['postgres', '-D', data, '-h', '127.0.0.1', '-p', port, '-c', 'unix_socket_directories='],
                env=env,
                stdin=subprocess.DEVNULL,
                stdout=log,
                stderr=subprocess.STDOUT,
            )
        stack.callback(stop, self.proc)
        deadline = time.monotonic() + 30
        while time.monotonic() < deadline and self.proc.poll() is None:
            try:
                self.system = psql(self.admin, 'SELECT system_identifier FROM pg_control_system()')
                if self.system.isdigit():
                    return
            except ValueError:
                time.sleep(0.2)
        raise RuntimeError('private cluster unavailable')

    def create(self, domain):
        check(domain in MODULES, 'invalid_domain')
        role = 'writer_' + domain
        password = secrets.token_hex(24)
        psql(
            self.admin,
            f"""CREATE ROLE {role} LOGIN PASSWORD '{password}';
            CREATE DATABASE {domain} OWNER {role};
            REVOKE ALL ON DATABASE {domain} FROM PUBLIC;""",
        )
        return dict(self.admin, PGDATABASE=domain, PGUSER=role, PGPASSWORD=password)

    def fence(self, pg):
        role = pg['PGUSER']
        check(role == 'writer_' + pg['PGDATABASE'] and pg['PGDATABASE'] in MODULES, 'invalid_writer')
        # 先停准入，不强杀正在提交的业务事务。未能排空立即封住后续切换。
        psql(self.admin, f'ALTER ROLE {role} NOLOGIN')
        deadline = time.monotonic() + 10
        while (
            psql(self.admin, f"SELECT count(*) FROM pg_stat_activity WHERE usename='{role}' AND state<>'idle'")
            != '0'
        ):
            check(time.monotonic() < deadline, 'pending_transactions')
            time.sleep(0.1)
        psql(
            self.admin,
            f"SELECT pg_terminate_backend(pid,3000) FROM pg_stat_activity WHERE usename='{role}' AND state='idle'",
        )
        return self.blocked(pg)

    def blocked(self, pg):
        role = pg['PGUSER']
        code, error = psql(pg, 'INSERT INTO rx13_write VALUES(99)', False)
        check(
            code != 0
            and 'not permitted to log in' in error
            and psql(self.admin, f"SELECT count(*) FROM pg_stat_activity WHERE usename='{role}'") == '0',
            'stale_writer',
        )
        count = int(
            psql(dict(self.admin, PGDATABASE=pg['PGDATABASE']), 'SELECT count(*) FROM rx13_write WHERE id=99')
        )
        check(count == 0, 'fence_bypassed')
        return {
            'system': self.system,
            'domain': pg['PGDATABASE'],
            'exitCode': code,
            'written': count,
            'atMs': now(),
        }


def archive(pg, path, restore=False):
    """固定本机原生工具，不从业务文档解析命令。仅还原本轮刚采集的可信备份。"""
    env = dict(pg, PATH=os.environ['PATH'], PGCONNECT_TIMEOUT='3')
    if restore:
        check(
            psql(pg, "SELECT count(*) FROM pg_tables WHERE schemaname NOT IN ('pg_catalog','information_schema')")
            == '0',
            'nonempty_target',
        )
        args = [
            'pg_restore',
            '--single-transaction',
            '--exit-on-error',
            '--no-owner',
            '--no-privileges',
            '-d',
            pg['PGDATABASE'],
            path,
        ]
    else:
        check(not path.exists(), 'duplicate_backup')
        args = ['pg_dump', '--format=custom', '--no-owner', '--no-privileges', '--file', path]
    subprocess.run(args, env=env, capture_output=True, timeout=180, check=True)
    return file_hash(path)


def schema(pg):
    body = psql(
        pg,
        """SELECT json_build_array(n.nspname,c.relname,c.relkind,a.attnum,a.attname,
           format_type(a.atttypid,a.atttypmod),a.attnotnull) FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
           JOIN pg_attribute a ON a.attrelid=c.oid WHERE n.nspname NOT LIKE 'pg_%' AND n.nspname<>'information_schema'
           AND c.relkind IN ('r','S','p') AND a.attnum>0 AND NOT a.attisdropped ORDER BY 1::text,n.nspname,c.relname,a.attnum;
           SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE connamespace IN
           (SELECT oid FROM pg_namespace WHERE nspname NOT LIKE 'pg_%' AND nspname<>'information_schema')
           ORDER BY conname,pg_get_constraintdef(oid);
           SELECT extname,extversion FROM pg_extension ORDER BY extname;
           SELECT schemaname,sequencename,last_value FROM pg_sequences ORDER BY 1,2""",
    )
    check('rx13_write' in body and len(body.splitlines()) > 3, 'empty_schema')
    return checksum(body)


def capture(mode, step, root, resources, callbacks, extended):
    """每次从新源执行到指定里程碑。每轮的两种宿主串行，任何失败均先停写再退出。"""
    check(
        mode in ('grpc', 'in-process') and step in STEPS and set(callbacks) == set(MODULES), 'snapshot_selection'
    )
    root.mkdir(mode=0o700)
    run_id = str(uuid.uuid4())
    record = {
        'mode': mode,
        'runId': run_id,
        'systems': [],
        'writers': [],
        'negative': [],
        'positive': [],
        'inventory': {},
        'backups': [],
        'restoredBackups': [],
        'step': step,
        'timeline': [],
    }
    level = STEPS.index(step)
    with ExitStack() as stack:

        def timeline(stage):
            entry = {'stage': stage, 'atMs': now()}
            record['timeline'].append(entry)
            with (root / 'timeline.jsonl').open('ab') as out:
                out.write(canonical(entry) + b'\n')
                out.flush()
                os.fsync(out.fileno())
            return entry['atMs']

        def create_site(name):
            clusters = [Cluster(stack, root / (name + '-' + str(i))) for i in range(2)]
            record['systems'].extend(c.system for c in clusters)
            return {d: [(c, c.create(d)) for c in (clusters if d == 'catalog' else clusters[:1])] for d in MODULES}

        def probe(site, value):
            for pairs in site.values():
                for c, pg in pairs:
                    found = psql(pg, f'INSERT INTO rx13_write VALUES({value}) RETURNING id')
                    check(found == str(value), 'writer_missing')
                    record['positive'].append(
                        {'system': c.system, 'domain': pg['PGDATABASE'], 'written': int(found), 'atMs': now()}
                    )

        def freeze(site):
            for pairs in site.values():
                for c, pg in pairs:
                    record['negative'].append(c.fence(pg))
            record['writers'].append([])

        def guard(site):
            for pairs in site.values():
                for c, pg in pairs:
                    record['negative'].append(c.blocked(pg))

        def bind(ctx, site, name):
            shards = [dict(pg) for _, pg in site[ctx['domain']]]
            ctx.update(shards=shards, pg=shards[0], site=name)

        def backup(site, label):
            result = {}
            for d, pairs in site.items():
                for n, (_, pg) in enumerate(pairs):
                    path = root / f'{label}-{d}-{n}.dump'
                    digest = archive(pg, path)
                    path.chmod(0o400)
                    result[d, n] = (path, digest, schema(pg))
                    record['backups'].append(
                        {'site': label, 'domain': d, 'shard': n, 'sha256': digest, 'atMs': now()}
                    )
            return result

        def restore(site, files):
            for d, pairs in site.items():
                for n, (_, pg) in enumerate(pairs):
                    path, digest, expected = files[d, n]
                    check(file_hash(path) == digest, 'backup_drift')
                    observed = archive(pg, path, True)
                    check(observed == digest and schema(pg) == expected, 'restore_drift')
                    record['restoredBackups'].append(
                        {'site': path.name.split('-')[0], 'domain': d, 'shard': n, 'sha256': observed}
                    )

        old = create_site('old')
        contexts = {}
        for d in SEED_ORDER:
            folder = root / d
            folder.mkdir(mode=0o700)
            ctx = {
                'domain': d,
                'mode': mode,
                'runId': run_id,
                'scope': 'joint-' + run_id[:12],
                'root': folder,
                'data': Path(resources['data']),
                'm2': Path(resources['m2']),
                'stack': stack,
                'state': {},
                'phase': 'extended' if extended else 'base',
            }
            bind(ctx, old, 'old')
            contexts[d] = ctx
            stack.callback(callbacks[d], 'cleanup', ctx)
            for pg in ctx['shards']:
                psql(pg, 'CREATE TABLE rx13_write(id int primary key)')
            if d == 'billing':
                record['billingSeedMs'] = now()
            record['inventory'][d] = {'seed': callbacks[d]('seed', ctx)}
        billing = record['inventory']['billing']['seed']
        check_billing_window(record['billingSeedMs'], billing, now())
        probe(old, 1)
        record['writers'].append(['old'])
        timeline('seed')
        snapshots = backup(old, 'old')
        for d, ctx in contexts.items():
            doc = record['inventory'][d]
            doc['delta'] = callbacks[d]('delta', ctx)
            validate_inputs(doc['seed'], doc['delta'], d, extended)
            latest = max(r['atMs'] for r in record['backups'] if r['domain'] == d)
            check(all(latest <= row['atMs'] <= now() for row in doc['delta']['commits']), 'not_post_backup')
        record['faultMs'] = timeline('delta')
        if level == 0:
            return record
        freeze(old)
        timeline('fence')
        if level == 1:
            return record
        new = create_site('new')
        restore(new, snapshots)
        guard(old)
        for d in REPLAY_ORDER:
            ctx = contexts[d]
            bind(ctx, new, 'new')
            doc = record['inventory'][d]
            applied = (replay_billing(record, callbacks[d], ctx)
                       if d == 'billing' else callbacks[d]('replay', ctx))
            check(
                applied['watermarks'] == doc['delta']['watermarks'] and applied['refs'] == doc['seed']['refs'],
                'metadata_drift',
            )
            doc['replay'] = applied
        record['readyMs'] = timeline('restore')
        if level == 2:
            return record
        probe(new, 2)
        record['writers'].append(['new'])
        for d, ctx in contexts.items():
            doc = record['inventory'][d]
            actual = callbacks[d]('read', ctx)
            check(fingerprint(actual['restored']) == fingerprint(doc['delta']['expected']), 'new_state_drift')
            doc['read'] = actual
        record['drainedMs'] = timeline('resume')
        reverse = backup(new, 'new')
        freeze(new)
        guard(old)
        timeline('return-fence')
        back = create_site('return')
        restore(back, reverse)
        # 反向回切只复核已结算义务，不重新使用已消费的资格。
        for d in REPLAY_ORDER:
            ctx = contexts[d]
            bind(ctx, back, 'return')
            doc = record['inventory'][d]
            check(callbacks[d]('replay', ctx) == doc['replay'], 'return_metadata_drift')
            current = callbacks[d]('read', ctx)
            check(fingerprint(current['restored']) == fingerprint(doc['delta']['expected']), 'return_state_drift')
            doc['return'] = current
            for pg in ctx['shards']:
                check(
                    psql(pg, 'SELECT array_agg(id ORDER BY id) FROM rx13_write') == '{1,2}', 'lost_reverse_write'
                )
        guard(old)
        guard(new)
        probe(back, 3)
        record['writers'].append(['old'])
        record['checkedMs'] = timeline('return')
    return record


def validate_capture(record, mode, step, extended):
    level = STEPS.index(step)
    check(
        record['mode'] == mode and record['step'] == step and str(uuid.UUID(record['runId'])) == record['runId'],
        'wrong_run',
    )
    count = [2, 2, 4, 6, 6][level]
    check(len(set(record['systems'])) == len(record['systems']) == count, 'site_overlap')
    check(record['writers'] == [['old'], [], ['new'], [], ['old']][: [1, 2, 2, 5, 5][level]], 'writer_order')
    expected_pairs = lambda systems: {(d, systems[n]) for d in MODULES for n in range(2 if d == 'catalog' else 1)}
    probes = record['positive']
    check(len(probes) == (18 if level >= 3 else 6), 'write_probe_count')
    for i in range(3 if level >= 3 else 1):
        check(
            {(row['domain'], row['system']) for row in probes if row['written'] == i + 1}
            == expected_pairs(record['systems'][i * 2 : i * 2 + 2]),
            'wrong_write_site',
        )
    denials = record['negative']
    check(
        len(denials) == [0, 6, 12, 30, 30][level]
        and all(row['exitCode'] != 0 and row['written'] == 0 for row in denials),
        'stale_writer',
    )
    for i, offset in enumerate([0, 0, 2, 0, 2][: len(denials) // 6]):
        check(
            {(row['domain'], row['system']) for row in denials[i * 6 : i * 6 + 6]}
            == expected_pairs(record['systems'][offset : offset + 2]),
            'missing_fence',
        )
    expected = ['seed', 'delta', 'fence', 'restore', 'resume', 'return-fence', 'return'][: [2, 3, 4, 7, 7][level]]
    timeline = record['timeline']
    check(
        [r['stage'] for r in timeline] == expected
        and [r['atMs'] for r in timeline] == sorted(r['atMs'] for r in timeline),
        'milestone_order',
    )
    check(record['faultMs'] == timeline[1]['atMs'], 'fault_clock')
    billing = record['inventory']['billing']['seed']
    check_billing_window(record['billingSeedMs'], billing, timeline[0]['atMs'])
    if level >= 2:
        check(timeline[2]['atMs'] <= record['billingReplayMs'] <= record['billingCompletedMs']
              <= record['readyMs'], 'billing_order')
        check_billing_window(record['billingSeedMs'], billing, record['billingCompletedMs'])
        check(record['readyMs'] == timeline[3]['atMs'], 'restore_clock')
    if level >= 3:
        check(
            record['drainedMs'] == timeline[4]['atMs'] and record['checkedMs'] == timeline[-1]['atMs'],
            'recovery_clock',
        )
    backups = record['backups']
    check(
        {(r['site'], r['domain'], r['shard']) for r in backups}
        == {
            (site, d, n)
            for site in (['old', 'new'] if level >= 3 else ['old'])
            for d in MODULES
            for n in range(2 if d == 'catalog' else 1)
        },
        'backup_inventory',
    )
    check(len({r['sha256'] for r in backups}) == len(backups) == (12 if level >= 3 else 6), 'backup_duplicates')
    expected_files = [{k: r[k] for k in ('site', 'domain', 'shard', 'sha256')} for r in backups]
    check(record['restoredBackups'] == (expected_files if level >= 2 else []), 'backup_provenance')
    check(set(record['inventory']) == set(MODULES), 'missing_domain')
    for d, doc in record['inventory'].items():
        validate_inputs(doc['seed'], doc['delta'], d, extended)
        if level >= 2:
            check(
                doc['replay']['refs'] == doc['seed']['refs']
                and doc['replay']['watermarks'] == doc['delta']['watermarks'],
                'reference_change',
            )
        if level >= 3:
            for site in ('read', 'return'):
                check(
                    fingerprint(doc[site]['restored']) == fingerprint(doc['delta']['expected']),
                    'restore_difference',
                )
                validate_faults(d, doc[site]['faults'])
