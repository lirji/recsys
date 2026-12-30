"""S25 两模式五域离线复核。只消费受限快照，不执行切换，不写入恢复目标。"""
import argparse
from hashlib import sha256
import json
from pathlib import Path
import re

from recovery_evidence import DOMAINS, FAMILIES, MODES, check, identity, index, natural, unique, verify


def digest(rows):
    ordered = index(rows, 'mode', 'key')
    check({m for m, _ in ordered} == MODES, 'missing_mode')
    data = [ordered[k] for k in sorted(ordered)]
    for row in data:
        check(set(row) == {'key', 'mode', 'fields'} and type(row['fields']) is dict and row['fields'],
              'invalid_fields')
    raw = json.dumps(data, sort_keys=True, ensure_ascii=False, allow_nan=False, separators=(',', ':'))
    return sha256(raw.encode()).hexdigest()


def reconcile_events(run):
    # 逻辑事件归并前，逐一比对每个投递阶段的物理副本和权威摘要。
    ledger = index(run['ledger'], 'event')
    copies = index(run['copies'], 'event', 'stage', 'copy')
    stages = {'outboxPublished', 'inbox', 'projection'}
    check({(e, s) for e, s, _ in copies} == {(e, s) for e, in ledger for s in stages}, 'copy_inventory')
    for (event, _, _), row in copies.items():
        checksum = row['sha256']
        check(re.fullmatch('[0-9a-f]{64}', checksum) and checksum == ledger[event,]['sha256'], 'copy_changed')
    for family in FAMILIES:
        group = [o for o in run['obligations'] if o['family'] == family]
        check(any(o['before'] == 'CAPTURED' for o in group)
              and any(o['before'] != 'CAPTURED' and o['after'] == 'CAPTURED' for o in group)
              and any(o['after'] == 'RELEASED' for o in group), 'opening_coverage')
    return len(copies)


def prefix(rows, fault):
    # 第一个不可恢复点之后的孤立记录不能推高连续水位。
    check(rows, 'empty_source')
    previous = recovered = size = 0
    for i, row in enumerate(rows, 1):
        at = natural(row['atMs'])
        check(previous <= at <= fault and type(row['recoverable']) is bool, 'source_order')
        previous = at
        if size == i-1 and row['recoverable']:
            recovered, size = at, i
    check(size, 'unknown_recovery_point')
    return dict(committedMs=previous, committedRows=len(rows), continuousMs=recovered, continuousRows=size)


def audit(doc):
    result = verify(doc, measure_only='approvedTargets' not in doc)
    runs = doc['runs']
    check(len({identity(r['runId']) for r in runs.values()}) == 2, 'shared_run')
    left, right = runs.values()
    for table, column in [('accounts','account'), ('obligations','qualification'), ('ledger','event')]:
        check(not {r[column] for r in left[table]}.intersection(r[column] for r in right[table]), 'shared_identity')
    result['physicalCopies'] = {m: reconcile_events(runs[m]) for m in sorted(MODES)}
    for domain in sorted(DOMAINS):
        src = doc['sources'][domain]
        for name in ('expected', 'restored'):
            check(digest(src[name]) == src[name+'Digest'], 'state_digest')
        rows = src['journal']
        check(all(natural(r['seq']) == i and r['mode'] in MODES for i, r in enumerate(rows, 1)), 'journal_gap')
        index(rows, 'mode', 'commitId')
        check(all(natural(src[k]) == v for k, v in prefix(rows, doc['faultMs']).items()), 'false_prefix')
        detail = result['sources'][domain]['byMode'] = {}
        for mode in sorted(MODES):
            p = prefix([r for r in rows if r['mode'] == mode], doc['faultMs'])
            lag = p['committedMs'] - p['continuousMs']
            lost = p['committedRows'] - p['continuousRows']
            detail[mode] = dict(rpoMs=lag, lostRows=lost)
            if 'approvedTargets' in doc:
                limit = doc['approvedTargets']['sources'][domain]
                ok = lag <= limit['rpoMs'] and lost <= limit['lostRows']
                detail[mode]['withinTargets'] = ok
                result['withinTargets'] &= ok
    return result


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('snapshot', type=Path)
    path = parser.parse_args().snapshot
    check(path.is_file() and not path.is_symlink() and path.stat().st_size <= 16*1024*1024, 'snapshot_size')
    result = audit(json.loads(path.read_text(), object_pairs_hook=unique))
    print(json.dumps(result, sort_keys=True))
    raise SystemExit(1 if result['withinTargets'] is False else 0)
