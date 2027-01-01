"""13 两种宿主、五域独占恢复。原命令行接口只消费快照，实际切换限专项运行器。"""

import argparse
import json
import re
import sys
from hashlib import sha256
from pathlib import Path

from recovery_evidence import (
    DOMAINS,
    FAMILIES,
    MODES,
    check,
    identity,
    index,
    natural,
    unique,
    verify,
)


def digest(rows):
    ordered = index(rows, 'mode', 'key')
    check({m for m, _ in ordered} == MODES, 'missing_mode')
    data = [ordered[k] for k in sorted(ordered)]
    for row in data:
        check(
            set(row) == {'key', 'mode', 'fields'} and type(row['fields']) is dict and row['fields'],
            'invalid_fields',
        )
    raw = json.dumps(data, sort_keys=True, ensure_ascii=False, allow_nan=False, separators=(',', ':'))
    return sha256(raw.encode()).hexdigest()


def reconcile_events(run):
    # 逻辑事件归并前，逐一比对每个投递阶段的物理副本和权威摘要。
    ledger = index(run['ledger'], 'event')
    copies = index(run['copies'], 'event', 'stage', 'copy')
    stages = {'outboxPublished', 'inbox', 'projection'}
    check({(e, s) for e, s, _ in copies} == {(e, s) for (e,) in ledger for s in stages}, 'copy_inventory')
    for (event, _, _), row in copies.items():
        checksum = row['sha256']
        check(re.fullmatch('[0-9a-f]{64}', checksum) and checksum == ledger[event,]['sha256'], 'copy_changed')
    for family in FAMILIES:
        group = [o for o in run['obligations'] if o['family'] == family]
        check(
            any(o['before'] == 'CAPTURED' for o in group)
            and any(o['before'] != 'CAPTURED' and o['after'] == 'CAPTURED' for o in group)
            and any(o['after'] == 'RELEASED' for o in group),
            'opening_coverage',
        )
    return len(copies)


def prefix(rows, fault):
    # 第一个不可恢复点之后的孤立记录不能推高连续水位。
    check(rows, 'empty_source')
    previous = recovered = size = 0
    for i, row in enumerate(rows, 1):
        at = natural(row['atMs'])
        check(previous <= at <= fault and type(row['recoverable']) is bool, 'source_order')
        previous = at
        if size == i - 1 and row['recoverable']:
            recovered, size = at, i
    check(size, 'unknown_recovery_point')
    return {'committedMs': previous, 'committedRows': len(rows), 'continuousMs': recovered, 'continuousRows': size}


def audit(doc):
    result = verify(doc, measure_only='approvedTargets' not in doc)
    runs = doc['runs']
    check(len({identity(r['runId']) for r in runs.values()}) == 2, 'shared_run')
    left, right = runs.values()
    for table, column in [('accounts', 'account'), ('obligations', 'qualification'), ('ledger', 'event')]:
        check(
            not {r[column] for r in left[table]}.intersection(r[column] for r in right[table]), 'shared_identity'
        )
    result['physicalCopies'] = {m: reconcile_events(runs[m]) for m in sorted(MODES)}
    for domain in sorted(DOMAINS):
        src = doc['sources'][domain]
        for name in ('expected', 'restored'):
            check(digest(src[name]) == src[name + 'Digest'], 'state_digest')
        rows = src['journal']
        check(all(natural(r['seq']) == i and r['mode'] in MODES for i, r in enumerate(rows, 1)), 'journal_gap')
        index(rows, 'mode', 'commitId')
        check(all(natural(src[k]) == v for k, v in prefix(rows, doc['faultMs']).items()), 'false_prefix')
        detail = result['sources'][domain]['byMode'] = {}
        for mode in sorted(MODES):
            p = prefix([r for r in rows if r['mode'] == mode], doc['faultMs'])
            lag = p['committedMs'] - p['continuousMs']
            lost = p['committedRows'] - p['continuousRows']
            detail[mode] = {'rpoMs': lag, 'lostRows': lost}
            if 'approvedTargets' in doc:
                limit = doc['approvedTargets']['sources'][domain]
                ok = lag <= limit['rpoMs'] and lost <= limit['lostRows']
                detail[mode]['withinTargets'] = ok
                result['withinTargets'] &= ok
    return result


from batch2_snapshot import MODULES, STEPS, capture, checksum, file_hash, hooks, refs, validate_capture

SCENARIOS = {
    '13/' + step: {
        'requires': ['13/' + STEPS[i - 1]] if i else [],
        'fault': 'writer-fence' if step == 'resume' else None,
    }
    for i, step in enumerate(STEPS)
}


def assemble(records):
    """串行演练以各自故障瞬间归零，不将两次切换之间的调度等待算成任一宿主的 RTO。"""
    fault = max(r['faultMs'] for r in records)

    def duration(field):
        return fault + max(r[field] - r['faultMs'] for r in records)

    doc = {
        'isolated': True,
        'externalSending': False,
        'realCharging': False,
        'runs': {},
        'offsets': [],
        'resumed': [],
        'sources': {},
        'faultMs': fault,
        'readyMs': duration('readyMs'),
        'checkedMs': duration('checkedMs'),
        'drainedMs': duration('drainedMs'),
    }
    expected_refs, observed_refs = {}, {}
    for rec in records:
        mode = rec['mode']
        inventory = rec['inventory']
        failures = {'stale_lease', 'rollback'}
        for domain, source in inventory.items():
            doc['offsets'].extend(source['seed']['offsets'])
            doc['resumed'].extend(source['return']['resumed'])
            failures.update(item['name'] for item in source['return']['faults'])
            for refs, values in [
                (expected_refs, dict(source['seed']['refs'], **source['delta']['watermarks'])),
                (observed_refs, dict(source['replay']['refs'], **source['replay']['watermarks'])),
            ]:
                for key, value in values.items():
                    refs.setdefault(key, []).append([mode, domain, value])
        doc['runs'][mode] = dict(
            inventory['billing']['return']['run'],
            writers=rec['writers'],
            runId=rec['runId'],
            faults=sorted(failures),
        )
    for field, refs in [('refs', expected_refs), ('restoredRefs', observed_refs)]:
        doc[field] = {k: checksum(sorted(values)) for k, values in refs.items()}
        key = 'backups' if field == 'refs' else 'restoredBackups'
        doc[field]['backup'] = checksum(
            [[{name: v[name] for name in ('site', 'domain', 'shard', 'sha256')} for v in r[key]] for r in records]
        )
    for domain in DOMAINS:
        expected, restored, journal = [], [], []
        for rec in records:
            mode = rec['mode']
            source = rec['inventory'][domain]
            expected.extend(dict(row, mode=mode) for row in source['delta']['expected'])
            restored.extend(dict(row, mode=mode) for row in source['return']['restored'])
            shift = fault - rec['faultMs']
            checkpoint = max(s['atMs'] for s in rec['backups'] if s['domain'] == domain and s['site'] == 'old')
            journal.append(
                {'commitId': 'backup-' + mode, 'atMs': checkpoint + shift, 'mode': mode, 'recoverable': True}
            )
            for commit in source['delta']['commits']:
                journal.append(
                    {
                        'commitId': commit['commitId'],
                        'atMs': commit['atMs'] + shift,
                        'mode': mode,
                        'recoverable': False,
                    }
                )
        journal.sort(key=lambda row: (row['atMs'], not row['recoverable']))
        for seq, row in enumerate(journal, 1):
            row['seq'] = seq
        doc['sources'][domain] = dict(
            expected=expected,
            restored=restored,
            journal=journal,
            expectedDigest=digest(expected),
            restoredDigest=digest(restored),
            **prefix(journal, fault),
        )
    return doc


ARTIFACTS = {'oldImage', 'newImage', 'oldClient', 'newClient', 'keyVersion'}


def check_versions(values):
    check(set(refs(values)) == ARTIFACTS and len(set(values.values())) == len(ARTIFACTS),
          'distinct_recovery_artifacts')


def version_inputs(data, provider):
    """清单摘要只取自已冻结的自然域模块，不信任运行参数、文件自签摘要或前次 15 的版本号。

    isolated/recovery-versions/manifest.json 为五个固定文件名到 SHA-256 的映射。
    两版服务镜像和客户端使用不可变制品原文，keyVersion 只含公开版本记录。
    自然域适配器须只读验证两版制品格式、已验来源、密钥版本及宿主支持，返回实读引用。
    该检查不能替代实测的旧端只读探针、两版命令与回切核对。
    """
    folder = data / 'isolated' / 'recovery-versions'
    manifest = folder / 'manifest.json'
    pin = getattr(provider, 'RECOVERY_VERSION_SHA256', None)
    if not pin or not manifest.is_file():
        return None
    check(manifest.resolve() == manifest and manifest.stat().st_size <= 4096, 'manifest_path')
    raw = manifest.read_bytes()
    check(sha256(raw).hexdigest() == pin, 'unapproved_versions')
    values = json.loads(raw, object_pairs_hook=unique)
    check_versions(values)
    for name, expected in values.items():
        path = folder / name
        check(path.resolve() == path and file_hash(path) == expected, 'artifact_drift')
    adapter = getattr(provider, 'recovery_version_inputs', None)
    if not callable(adapter):
        return None
    check(adapter(folder) == values, 'adapter_version_mismatch')
    return values


def match_versions(record, versions):
    check_versions(versions)
    actual = record['inventory']['natural']['seed']['refs']
    check(all(actual[k] == expected for k, expected in versions.items()), 'version_input_drift')


def precheck(data, provider):
    """拒绝未获核验的版本；两份自然原文也必须在建库前通过业务方的完整校验。"""
    try:
        versions = version_inputs(data, provider)
    except (OSError, ValueError, RuntimeError, TypeError, KeyError, AssertionError):
        return 'RECOVERY_VERSION_EVIDENCE_INVALID', None
    if not versions:
        return 'RECOVERY_VERSION_EVIDENCE_MISSING', None
    reader = getattr(provider, 'frozen_natural', None)
    if not callable(reader) or not (data / 'isolated' / 'natural-inputs.json').is_file():
        return 'NATURAL_SOURCE_BINDINGS_MISSING', None
    try:
        sources = {reader(dict(data=data, mode=mode))[0]['runId'] for mode in MODES}
        check(len(sources) == 2, 'reused_source')
    except (OSError, ValueError, RuntimeError, TypeError, KeyError, IndexError, AssertionError):
        return 'NATURAL_SOURCE_BINDINGS_INVALID', None
    return None, versions


def run_case(key, root, resources, emit):
    import shutil

    step = key.split('/')[1]
    callbacks = hooks()
    if set(callbacks) != set(MODULES):
        emit('blocked', {'reason': 'RECOVERY_SOURCE_HOOKS_MISSING'})
        return
    # hooks 已检查同目录模块来源。此处不从计划动态导入用户指定模块。
    reason, versions = precheck(Path(resources['data']), sys.modules.get(MODULES['natural']))
    if reason:
        emit('blocked', {'reason': reason})
        return
    if any(not shutil.which(command) for command in ('initdb', 'postgres', 'psql', 'pg_dump', 'pg_restore')):
        emit('blocked', {'reason': 'RECOVERY_POSTGRES_REQUIRED'})
        return
    extended = resources.get('recoveryPhase', 'base') == 'extended'
    target = resources['runId'] + '/' + step
    emit('ready', dict(target=target, extended=extended, domains=sorted(MODULES), versions=versions))
    records = []
    for mode in ('in-process', 'grpc'):
        record = capture(mode, step, root / mode, resources, callbacks, extended)
        validate_capture(record, mode, step, extended)
        match_versions(record, versions)
        records.append(record)
    if step == 'resume':
        emit(
            'fault',
            {'target': target, 'effective': all(r['writers'][1] == [] for r in records), 'fault': 'writer-fence'},
        )
    emit('observed', {'target': target, 'records': records})
    if step in ('resume', 'recheck'):
        doc = assemble(records)
        result = audit(doc)
        check(result['withinTargets'] is None and result['switchAuthorized'] is False, 'unauthorized_goal')
        (root / 'recovery.json').write_text(json.dumps(doc, sort_keys=True, allow_nan=False))
        (root / 'source-diffs.json').write_text(json.dumps(result, sort_keys=True))
        if step == 'resume':
            emit('disabled', {'target': target, 'effective': not all(r['writers'][2] == ['new'] for r in records)})
            emit('recovered', {'target': target, 'healthy': all(r['writers'][-1] == ['old'] for r in records)})


def verify_case(spec, rows):
    try:
        ready = rows[0]['data']
        step = rows[0]['binding']['case']
        check(
            step in STEPS and type(ready['extended']) is bool and ready['domains'] == sorted(MODULES), 'selection'
        )
        check(all(r['data']['target'] == rows[0]['binding']['runId'] + '/' + step for r in rows), 'target')
        records = next(row['data']['records'] for row in rows if row['stage'] == 'observed')
        check(
            [r['mode'] for r in records] == ['in-process', 'grpc'] and records[0]['runId'] != records[1]['runId'],
            'mode_order',
        )
        check(set(records[0]['systems']).isdisjoint(records[1]['systems']), 'shared_cluster')
        check(records[0]['timeline'][-1]['atMs'] <= records[1]['timeline'][0]['atMs'], 'mode_overlap')
        for rec in records:
            validate_capture(rec, rec['mode'], step, ready['extended'])
            match_versions(rec, ready['versions'])
        if step in ('resume', 'recheck'):
            result = audit(assemble(records))
            check(result['withinTargets'] is None and result['switchAuthorized'] is False, 'targets')
        return (
            ('MEASURED', 'RECOVERY_TARGETS_UNAPPROVED')
            if step == 'recheck'
            else ('PASS', 'RECOVERY_STAGE_VERIFIED')
        )
    except (KeyError, ValueError, TypeError, StopIteration, IndexError, AttributeError):
        return 'FAIL', 'RECOVERY_INVARIANT_FAILED'


def remaining_case(resources, rows):
    import subprocess

    marker = resources['runId'] + '/13/' + rows[0]['binding']['case'] + '/1/'
    proc = subprocess.run(['pgrep', '-f', marker], capture_output=True, text=True, check=False, timeout=5)
    check(proc.returncode in (0, 1), 'process_inspection')
    return proc.stdout.splitlines()


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('snapshot', type=Path)
    path = parser.parse_args().snapshot
    check(path.is_file() and not path.is_symlink() and path.stat().st_size <= 16 * 1024 * 1024, 'snapshot_size')
    result = audit(json.loads(path.read_text(), object_pairs_hook=unique))
    print(json.dumps(result, sort_keys=True))
    raise SystemExit(1 if result['withinTargets'] is False else 0)
