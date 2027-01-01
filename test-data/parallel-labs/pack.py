"""拼装或只读复核本地合成专项输入。既不访问服务，也不产生实测结论。"""
import argparse
from collections import Counter, defaultdict
import csv
from hashlib import sha256
import json
from pathlib import Path
import random
import sys

import events

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / 'scripts'))
import batch2_cvr
import batch2_experiment
import batch2_observation
import batch2_recovery
import batch2_search
from test_batch2_recovery import expanded


def require(condition, message):
    if not condition:
        raise ValueError(message)


def digest(path):
    return sha256(path.read_bytes()).hexdigest()


def read(path):
    return json.loads(path.read_bytes())


def write(path, payload):
    with path.open('x', encoding='utf-8') as stream:
        json.dump(payload, stream, indent=2, sort_keys=True, ensure_ascii=False, allow_nan=False)
        stream.write('\n')


def catalog_queries(business):
    """按有效别名连接词族。同一缩写、同音词或别名关联的片名不能拆开抽样。"""
    manifest = read(business / 'manifest.json')
    require(manifest['scope'] == 'synthetic_parallel_v1', '业务批次不符')
    files = ['item.csv', 'search_families.csv', 'search_alias.csv']
    pins = [digest(business / name) for name in files]
    require(pins == [manifest['sha256'][name] for name in files], '目录与清单不符')
    snapshot = sha256(''.join(pins).encode()).hexdigest()

    def rows(name):
        with (business / name).open(encoding='utf-8', newline='') as stream:
            yield from csv.DictReader(stream)

    movies = list(rows('search_families.csv'))
    ids = [m['item_id'] for m in movies]
    require(len(set(ids)) == len(ids) == 1024 and
            ids == [m['item_id'] for m in rows('item.csv')], '目录与词族不一致')
    lookup, family = defaultdict(set), {i: i for i in ids}

    def root(i):
        while i != family[i]:
            i = family[i]
        return i

    for alias in rows('search_alias.csv'):
        if (alias['scope'], alias['generation'], alias['deleted']) != (manifest['scope'], 'g1', 'False'):
            continue
        hits = lookup[alias['norm']]
        item = alias['item_id']
        for other in hits:
            a, b = sorted((root(item), root(other)))
            family[b] = a
        hits.add(item)

    rng = random.Random(327)
    queries = []

    def add(group, query, hits, source=None):
        key = 'q%04d' % (len(queries) + 1)
        family_id = root(source or min(hits)) if source or hits else key
        queries.append(dict(queryId=key, familyId=family_id, snapshot=snapshot,
                            group=group, query=query, positive=bool(hits),
                            grades={i: 3 if i in hits else 0 for i in ids}))

    # 七类各 40 个，长尾限定目录末 80 部，另加入全拼和缩写全部歧义。
    for group, column in [('simplified', 'simplified'), ('traditional', 'traditional'),
                          ('pinyin', 'pinyin'), ('initials', 'initials'), ('english', 'english'),
                          ('year', 'english'), ('long-tail', 'english')]:
        eligible = movies[-80:] if group == 'long-tail' else movies[:-80]
        if group == 'traditional':
            eligible = [m for m in eligible if m[column] != m['simplified']]
        if group in ('initials', 'pinyin'):
            eligible = [m for m in eligible if len(lookup[m[column]]) == 1]
        for m in rng.sample(eligible, 40):
            q = m[column]
            hits = lookup[q.lower().replace(' ', '')]
            require(hits == {m['item_id']}, '单义词条缺失或冲突 ' + q)
            if group == 'year':
                q += ' (' + m['year'] + ')'
            if group == 'long-tail':
                q = q.upper()
            add(group, q, hits)
    for field, group, count in [('pinyin', 'homophone', 40), ('initials', 'ambiguous-initials', 90)]:
        ambiguous = sorted({m[field] for m in movies if len(lookup[m[field]]) > 1})
        require(len(ambiguous) == count, '歧义分组不足 ' + group)
        for q in ambiguous:
            add(group, q, lookup[q])
    require(lookup['别馆'] == {ids[3], ids[4]}, '同名别名缺失')
    add('ambiguous-alias', '别馆', lookup['别馆'])
    for m in rng.sample(movies, 20):
        add('wrong-year', m['english'] + ' (' + str(int(m['year']) - 1) + ')', set(), m['item_id'])
    for m in movies[:8]:
        q = m['simplified'][:-1] + '错'
        require(not lookup[q], '错字已被目录收录')
        add('misspelling', q, set(), m['item_id'])
    for q in ['旧站', '外部词', '退役词'] + ['未收录电影%02d' % i for i in range(9)]:
        require(not lookup[q], '无结果词已命中')
        add('absent', q, set())
    require(len({q['query'] for q in queries}) == len(queries) == 451, '查询数或去重异常')
    return queries


def search(root, assemble):
    queries = catalog_queries(root / 'business')
    folder = root / 'labs/search'
    path = folder / 'queries.jsonl'
    if assemble:
        folder.mkdir()
        with path.open('x', encoding='utf-8') as data, (folder / 'queries.csv').open(
                'x', encoding='utf-8', newline='') as summary:
            writer = csv.writer(summary, lineterminator='\n')
            writer.writerow(['queryId', 'group', 'familyId', 'query', 'expectedItemIds'])
            for q in queries:
                data.write(json.dumps(q, ensure_ascii=False, separators=(',', ':')) + '\n')
                writer.writerow([q['queryId'], q['group'], q['familyId'], q['query'],
                                 ' '.join(i for i, g in q['grades'].items() if g)])
    with path.open(encoding='utf-8') as stream:
        require([json.loads(line) for line in stream] == queries, '查询标注与当前目录不一致')
    # 用理想答案在内存中验证评分器契约。绝不把这些行写成真实策略输出。
    ideal = (dict(queryId=q['queryId'], snapshot=q['snapshot'], arm=arm, status='ok', us=0,
                  items=[i for i, g in q['grades'].items() if g])
             for q in queries for arm in batch2_search.ARMS)
    result = batch2_search.evaluate(queries, ideal)
    for arm in result['arms'].values():
        require(arm['all']['recall10'] == 1 and arm['empty'] == 40 and arm['falseHit'] == 0,
                '检索标注或计分约定异常')
    return result['groups']


def window(empty):
    """两实例流量为 9 比 1。先聚合桶再求分位数，不能取两边分位数的均值。"""
    rows = []
    for i in range(61):
        at = 1000 + i * 15000
        n = 0 if empty else i
        rows.extend([dict(instance='a', atMs=at, release='v1', buckets=[90*n]*3, errors=0),
                     dict(instance='b', atMs=at, release='v1', buckets=[0, 10*n, 10*n], errors=n)])
    expected = (dict(requests=0, qps=0, errorRate=None, p95=None, p99=None) if empty else
                dict(requests=6000, qps=6000/900, errorRate=.01, p95=55, p99=91))
    return dict(instances=['a', 'b'], boundsMs=[10, 100], fromMs=1000, toMs=901000,
                release='v1', samples=rows, observed=expected)


def operational(labs, assemble):
    folder = labs / 'operations'
    if assemble:
        folder.mkdir()
        (folder / 'reject').mkdir()
        write(folder / 'recovery.json', expanded())
        write(folder / 'active.json', window(False))
        write(folder / 'idle.json', window(True))
    result = batch2_recovery.audit(read(folder / 'recovery.json'))
    require(result['switchAuthorized'] is False and result['withinTargets'] is None and
            all(v['lostRows'] == 2 for v in result['sources'].values()), '恢复预期不符')
    for name, count in [('active', 6000), ('idle', 0)]:
        actual = batch2_observation.compare(read(folder / (name + '.json')))
        require(actual['requests'] == count, '观测请求总量异常')

    def rejected(name, verify, data, reason=None):
        path = folder / 'reject' / (name + '.json')
        if assemble:
            write(path, data)
        doc = read(path)
        require(doc == data, '反例内容不符 ' + name)
        try:
            verify(doc)
        except ValueError as exc:
            require(reason is None or str(exc) == reason, '未检出预期故障 ' + name)
            return
        raise ValueError('反例未拒绝 ' + name)

    for reason in ('duplicate_identity', 'writer_fence', 'copy_changed', 'journal_gap',
                   'offset_gap', 'history_lost', 'version_or_scope_drift', 'state_digest'):
        case = expanded()
        run = case['runs']['grpc']
        if reason == 'duplicate_identity':
            run['ledger'].append(run['ledger'][0])
        elif reason == 'writer_fence':
            run['writers'][1] = ['old', 'new']
        elif reason == 'copy_changed':
            run['copies'][0]['sha256'] = 'a' * 64
        elif reason == 'journal_gap':
            case['sources']['features']['journal'][-1]['seq'] += 1
        elif reason == 'offset_gap':
            case['resumed'][0]['start'] += 1
        elif reason == 'history_lost':
            case['resumed'][0]['earliest'] = 11
        elif reason == 'version_or_scope_drift':
            case['restoredRefs']['revocation'] = 'stale'
        else:
            case['sources']['seen']['restored'][0]['fields']['count'] += 1
        rejected(reason, batch2_recovery.audit, case, reason)
    missing, average, reset, mixed = [window(False) for _ in range(4)]
    missing['samples'].pop()
    average['observed']['p99'] = (9.9 + 99.1) / 2
    reset['samples'][60]['buckets'] = [0, 0, 0]
    mixed['samples'][60]['release'] = 'v2'
    for name, data in [('missing', missing), ('mean_p99', average), ('reset', reset), ('mixed', mixed)]:
        rejected(name, batch2_observation.compare, data)


def offline(labs):
    cvr, objectives = labs / 'cvr', labs / 'objectives'
    batch2_cvr.audit(cvr)
    manifest = read(cvr / 'manifest.json')
    require(manifest['mode'] == 'SYNTHETIC' and manifest['samplesSha256'] == digest(cvr / 'samples.csv')
            and manifest['lineageSha256'] == digest(cvr / 'lineage.jsonl'), '广告样本来源或摘要不符')
    experiment = batch2_experiment.verify(labs / 'experiment')
    require(experiment['aa']['raw_diff'] == 0 and experiment['ab']['raw_diff'] == .25, '实验反算不符')
    sample = read(objectives / 'samples.json')
    for key in ('observations', 'targets'):
        require(sample[key] == digest(objectives / (key + '.json')), '排序输入变化 ' + key)
    rows = sample['rows']
    require(sample['source'] == 'SANDBOX' and sample['uniqueUsers'] == sample['retentionUsers'] == 600
            and not sample['embargoed'] and all(len(row['dense']) == 5 for row in rows)
            and Counter(row['split'] for row in rows) == dict(train=1200, calibrate=600, test=600),
            '排序分组不符')
    return {key: sum(row[key] is not None for row in rows)
            for key in ('click', 'play', 'watched', 'completed', 'favorite')}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('root', type=Path)
    parser.add_argument('--assemble', action='store_true', help='仅首次用，要求已有离线作业输出')
    args = parser.parse_args()
    labs, business = args.root / 'labs', args.root / 'business'
    require(not labs.is_symlink() and not business.is_symlink(), '不允许软链接目录')
    pinned = Path(__file__).resolve().parents[1] / 'parallel/manifest.json'
    require(digest(business / 'manifest.json') == digest(pinned), '请使用同版本业务样本')
    for name, pin in read(pinned)['sha256'].items():
        require(digest(business / name) == pin, '业务输入发生变化 ' + name)
    counts = offline(labs)
    events.check(args.root, args.assemble)
    operational(labs, args.assemble)
    groups = search(args.root, args.assemble)
    # 只枚举当前目录，不按清单提供的路径读取其他文件。
    files = {}
    for p in sorted(labs.rglob('*')):
        require(not p.is_symlink(), '不允许软链接')
        if p.is_file() and p != labs / 'manifest.json':
            files[p.relative_to(labs).as_posix()] = digest(p)
    manifest = dict(scope='synthetic-parallel-labs-v1', usage='SYNTHETIC_ONLY',
                    businessManifest=digest(args.root / 'business/manifest.json'),
                    observedLabels=counts, searchGroups=groups, sha256=files)
    if args.assemble:
        write(labs / 'manifest.json', manifest)
    require(read(labs / 'manifest.json') == manifest, '与导出清单不一致')
    print('PASS 合成专项输入', len(files), '个文件，查询', sum(groups.values()), '条，拒绝反例 12 份')


if __name__ == '__main__':
    main()
