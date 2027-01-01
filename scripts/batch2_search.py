"""38/40 合成全标注池离线比较。拒绝缺臂、混用快照和未标注物品。"""
import argparse
import csv
from contextlib import contextmanager
import hashlib
import os
import secrets
import subprocess
import time
from collections import Counter, defaultdict
import json
import re
import unicodedata
from math import ceil, log2
from pathlib import Path
from random import Random
from statistics import mean

ARMS = ('english', 'lexical', 'semantic', 'fusion', 'rerank')
METRICS = ('ndcg10', 'mrr10', 'recall10')


def check(valid):
    if not valid:
        raise ValueError('评测分母、版本、标注或结果不完整')


def normalized(text):
    check(isinstance(text, str))
    key = ''.join(unicodedata.normalize('NFKC', text).casefold().split())
    check(key)
    return key


def audit_splits(**partitions):
    """在启封前对受控意图清单做交集检查。aliases 含译名、拼音和近似变体，itemIds 用统一目录编号。
    历史 79 条沿用 family/truth，允许原有重复变体，不能把旧答案带入另一分区。
    """
    owners, counts = {}, {}
    for split, rows in partitions.items():
        families, queries = set(), set()
        for row in rows:
            family = normalized(row.get('familyId', row.get('family')))
            query = normalized(row['query'])
            if query in queries and split != 'regression':
                raise ValueError('分区内重复查询')
            queries.add(query)
            families.add(family)
            keys = {('family', family)}
            aliases = row.get('aliases', [])
            ids = row.get('itemIds', row.get('truth', []))
            check(isinstance(aliases, list) and isinstance(ids, list))
            for word in [query, *aliases]:
                # 错年空结果仍属于原片，不能用年份拆分训练和留出。
                keys.add(('query', re.sub(r'(?<=.)\([0-9]{4}\)$', '', normalized(word))))
            targets = [i for i, grade in row.get('grades', {}).items() if grade >= 2]
            for item in [*ids, *targets]:
                check(type(item) in (int, str))
                keys.add(('item', normalized(str(item))))
            for key in keys:
                previous = owners.setdefault(key, (split, family))
                if previous[0] != split:
                    raise ValueError('跨分区词族泄漏')
                if previous[1] != family and split != 'regression':
                    raise ValueError('同族被拆分')
        check(queries)
        counts[split] = dict(families=len(families), uniqueQueries=len(queries))
    return counts


def blind_pool(queries, rows, rng):
    """只输出待标注对，调用方保管随机种子和版本，双人独立标注，冲突交第三人。"""
    expected, seen, pairs = {}, set(), set()
    for query in queries:
        key = query['queryId']
        targets = query['itemIds']
        check(key and key not in expected and isinstance(targets, list)
              and all(isinstance(i, str) and i for i in targets))
        expected[key] = query
        pairs.update((key, item) for item in targets)
    check(expected and len({q['snapshot'] for q in expected.values()}) == 1)
    audit_splits(pool=expected.values())
    for row in rows:
        key, arm, items = row['queryId'], row['arm'], row['items']
        check(key in expected and row['snapshot'] == expected[key]['snapshot']
              and arm in ARMS and (key, arm) not in seen and row['status'] == 'ok'
              and isinstance(items, list) and all(isinstance(i, str) and i for i in items)
              and len(set(items)) == len(items))
        seen.add((key, arm))
        pairs.update((key, item) for item in items[:20])
    check(len(seen) == len(expected) * len(ARMS))
    pool = [dict(queryId=q, itemId=i) for q, i in sorted(pairs)]
    rng.shuffle(pool)
    return pool


def score(grades, items):
    def gain(values):
        return sum((2**g - 1) / log2(i + 2) for i, g in enumerate(values[:10]))
    ideal = gain(sorted(grades.values(), reverse=True))
    hits = [grades[item] for item in items[:10]]
    relevant = sum(g >= 2 for g in grades.values())
    check(relevant)
    return (gain(hits) / ideal, next((1/i for i, g in enumerate(hits, 1) if g >= 2), 0),
            sum(g >= 2 for g in hits) / relevant)


def paired(pairs):
    # 整族有放回抽样，每次按抽中族内的实际查询数重新加权。
    families = defaultdict(list)
    for family, delta in pairs:
        families[family].append(delta)
    if len(families) < 2:
        return dict(n=len(pairs), families=len(families), interval=None)
    groups = [(sum(rows), len(rows)) for _, rows in sorted(families.items())]
    rng = Random(20261230)
    draws = []
    for _ in range(2000):
        sample = rng.choices(groups, k=len(groups))
        draws.append(sum(x for x, _ in sample) / sum(n for _, n in sample))
    draws.sort()
    return dict(n=len(pairs), families=len(groups), delta=mean(x for _, x in pairs),
                interval=[draws[49], draws[1949]])


def evaluate(queries, rows):
    expected, data = {}, {}
    for q in queries:
        key = q['queryId']
        grades = q['grades']
        check(key and key not in expected and q['familyId'] and q['snapshot'] and q['group']
              and type(q['positive']) is bool and grades and all(type(g) is int and 0 <= g <= 3
              for g in grades.values()) and q['positive'] == (max(grades.values()) >= 2))
        expected[key] = q
    check(expected and len({q['snapshot'] for q in expected.values()}) == 1)
    if any('query' in q for q in expected.values()):
        audit_splits(evaluation=expected.values())
    for r in rows:
        key, arm, items = r['queryId'], r['arm'], r['items']
        check(key in expected and arm in ARMS and (key, arm) not in data)
        q = expected[key]
        check(r['snapshot'] == q['snapshot'] and isinstance(items, list)
              and len(items) == len(set(items)) and set(items) <= q['grades'].keys()
              and type(r['us']) is int and r['us'] >= 0
              and r['status'] in ('ok', 'fallback', 'error', 'timeout', 'refused'))
        returned = r['status'] in ('ok', 'fallback')
        check(returned or not items)
        data[key, arm] = (r, score(q['grades'], items) if q['positive'] else None)
    check(len(data) == len(expected)*len(ARMS))
    result = dict(groups=Counter(q['group'] for q in expected.values()), arms={}, comparisons={})
    for arm in ARMS:
        group = [data[key, arm] for key in expected]
        times = sorted(r['us'] for r, _ in group)
        returned = [(r, s) for r, s in group if r['status'] in ('ok', 'fallback')]
        summary = dict(status=Counter(r['status'] for r, _ in group),
                       empty=sum(not r['items'] for r, _ in returned),
                       positiveEmpty=sum(not r['items'] for r, s in returned if s is not None),
                       falseHit=sum(bool(r['items']) for r, s in returned if s is None),
                       p95Us=times[ceil(len(times)*.95)-1], p99Us=times[ceil(len(times)*.99)-1])
        for label in ('all', 'ok'):
            scores = [s for r, s in group if s is not None and (label == 'all' or r['status'] == 'ok')]
            summary[label] = dict(n=len(scores), **{m: mean(s[i] for s in scores) if scores else None
                                                      for i, m in enumerate(METRICS)})
        result['arms'][arm] = summary
    for before, after in [('lexical', 'fusion'), ('fusion', 'rerank')]:
        for label in ('all', 'ok'):
            subset = []
            for key, q in expected.items():
                a, x = data[key, before]
                b, y = data[key, after]
                if q['positive'] and (label == 'all' or a['status'] == b['status'] == 'ok'):
                    subset.append((normalized(q['familyId']), x, y))
            result['comparisons'][after+'-'+before+'-'+label] = {
                m: paired([(f, y[i]-x[i]) for f, x, y in subset]) for i, m in enumerate(METRICS)}
    return result


# 场景相互独立建库。外部 14、34、08 等前置由总控按批次复核。
SCENARIOS = {
    '40/ablation': dict(requires=[], fault=None),
    '40/budget': dict(requires=[], fault='SEMANTIC_TIMEOUT'),
    '40/compare': dict(requires=['40/ablation'],fault=None),
    '39/suggest': dict(requires=[], fault=None),
    '39/ime': dict(requires=['39/suggest'], fault=None),
    '39/race': dict(requires=['39/suggest'], fault='REDIS_DISCONNECTED'),
    '38/holdout': dict(requires=['38/dictionary'], fault=None),
    '38/dictionary': dict(requires=[], fault='MID_BATCH_DISCONNECT'),
}
PROJECT = Path(__file__).resolve().parents[1]
ZERO = '0'*64


def digest(obj):
    return hashlib.sha256(encoded(obj)).hexdigest()


def encoded(obj):
    return json.dumps(obj, sort_keys=True, separators=(',', ':'), ensure_ascii=False, allow_nan=False).encode()


def word(text, kind='title', locale='zh', suggest=True):
    return dict(locale=locale, kind=kind, text=text, reference='synthetic-lab', suggest=suggest)


def document(item, *words):
    return dict(itemId=item, deleted=not words, words=list(words))


def dictionary_inputs(directory=None):
    """先由独立输入生成预期链，复核时从固定合成源重算，拒绝从水位抄摘要。"""
    key = dict(scope='test', generation='g1')
    dataset = 'd'*64
    full = [document(1, word('海上灯塔 (2021)'), word('Sea Light', 'alias', 'en')),
            document(2, word('远方书屋')), document(3, *(word(f'别名{i}', 'alias') for i in range(32)))]
    full.extend(document(i, word(f'样本编号{i}')) for i in range(4, 501))
    delta = [document(1, word('新城公园')), document(2)]
    pins = {}

    def save(name, obj):
        pin = pins[name] = digest(obj)
        if directory:
            (directory/(pin+'.json')).write_bytes(encoded(obj))
        return pin

    def batch(name, revision, previous, docs, generation='g1'):
        return save(name, dict(key=dict(key, generation=generation), dataset=dataset,
                               approval='synthetic-lab', revision=revision, previous=previous, documents=docs))

    old = batch('old', 1, ZERO, full[:2], 'old')
    first = batch('first', 1, ZERO, full)
    last = batch('last', 2, first, [document(501, word('长尾'))])
    save('chain', dict(schema=1, batches=[first, last]))
    batch('overflow', 1, ZERO, full+[document(501, word('长尾'))])
    batch('tooManyWords', 1, ZERO, [document(3, *full[2]['words'], word('第三十三'))])
    batch('conflict', 2, first, delta)
    batch('gap', 4, last, delta)
    batch('wrong', 3, old, delta)
    batch('delta', 3, last, delta)
    return pins


OLD_LABELS = '102c8b7856cdb1c4b5d1c99a0e6b24ce8a46f0c24380b23df1e9000f4993ad43'
OLD_CHAIN = 'c431bccd71a28bcb91fdae0ac686becf8b1fc8e2d439e868f76b92f7973bc67a'
PUBLIC = '20b8d4d2d8ab9a2e6094343ceb2df4bf2b49054eba407c53685b43e9bd601145'
TRAIN = '036ca34357ec70296f990ecf855b82874b1c66291c2ce6b4a2ccc745952e999a'


def independent():
    """只从独立目录产生意图和答案，检索输出不参与标注。"""
    docs, labels = [], []
    first = list(zip('竹帆曲荷墨柳松柏', 'zhu fan qu he mo liu song bai'.split()))
    last = list(zip('港舟亭泉莲', 'gang zhou ting quan lian'.split()))
    for a, pa in first:
        for b, pb in last:
            base = a+b
            stem = pa+pb
            n = len(labels)//9
            for group, text, value, kind in [
                    ('simplified', base+'修理铺', base+'修理铺', 'translation'),
                    ('traditional', base+'鐘樓', base+'鐘樓', 'alias'),
                    ('pinyin', stem+'jishi', pa+' '+pb+' ji shi', 'pinyin'),
                    ('initials', pa[0]+pb[0]+'fn', (pa[0]+pb[0]+'fn').upper(), 'initials'),
                    ('homophone', stem+'shiji', stem+'shiji', 'pinyin'),
                    ('year', base+'码头 (2009)', base+'码头 (2009)', 'translation'),
                    ('english', 'Amber '+pa+' '+pb+' Workshop', 'Amber '+pa+' '+pb+' Workshop', 'title'),
                    ('long-tail', '悄悄抵达'+base+'的人', '悄悄抵达'+base+'的人', 'translation')]:
                item = 74000001+len(docs)
                targets = [str(item)]
                title = text if kind == 'title' else f'Lantern {group} {stem}'
                words = [word(title, 'title', 'en')]
                if kind != 'title':
                    words.append(word(text, kind))
                if group == 'initials':
                    words.append(word(base+'飞鸟', 'translation'))
                if group == 'traditional':
                    words.append(word(base+'钟楼', 'translation'))
                if group == 'homophone':
                    words.append(word(base+'诗集', 'translation'))
                    targets.append(str(item+1))
                docs.append(document(item, *words))
                if group == 'homophone':
                    docs.append(document(item+1, word('Archive '+stem, 'title', 'en'),
                                         word(base+'市集', 'translation'), word(text, kind)))
                family = 'f'+str(item)
                labels.append(dict(queryId='h%04d'%len(labels), familyId=family, group=group, query=value,
                                   aliases=[w['text'] for d in docs[-len(targets):] for w in d['words']],
                                   itemIds=targets, exact=len(targets)==1))
                if group == 'year':
                    negative = [base+'码头 (2018)', base+'码投', '未编目'+base][n%3]
                    labels.append(dict(queryId='h%04d'%len(labels), familyId=family, group='negative',
                                       query=negative, itemIds=[], exact=False))
    return docs, labels


def training_terms():
    # 按已冻结训练程序的字符生成器复现 500 训练和 100 调参族。程序变更须重核。
    path = PROJECT/'recsys-offline/train/train_search_pairs.py'
    check(hashlib.sha256(path.read_bytes()).hexdigest() == TRAIN)
    rng, history, seen = Random(107), [], set()
    while len(history) < 600:
        alphabet = ('abcdefghijklmnopqrstuvwxyz','月夜海岸灯塔星空原野春夏秋冬四季岛旅行风花雪山远方光河沙路桥边荫草')[len(history)%2]
        length = rng.randint(4,13)
        key = ''.join(rng.choice(alphabet) for _ in range(length))
        if key in seen:
            continue
        seen.add(key)
        year = str(rng.randint(1900,2025))
        wrong = ''.join(rng.choice(alphabet) for _ in range(length))
        history.append(dict(query=key, familyId='train'+str(len(history)), aliases=[
            key+year,key+wrong[:2],wrong,wrong[:length//2]+key[length//2:],key[::-1],wrong+year,key[:2]+wrong]))
    return history


def pinned(file, pin):
    check(not file.is_symlink() and file.is_file())
    raw = file.read_bytes()
    check(hashlib.sha256(raw).hexdigest() == pin)
    return raw


def pools(data):
    def old(pin):
        return json.loads(pinned(data/'search-public'/(pin+'.json'), pin))
    legacy = old(OLD_LABELS)
    docs = [doc for pin in old(OLD_CHAIN)['batches'] for doc in old(pin)['documents']]
    old_labels = [dict(queryId='r%03d'%i, familyId=r['family'], query=r['query'], group=r['group'],
                       itemIds=list(map(str,r['truth'])), exact=r['group'] in
                       ('en-exact','zh-title','zh-variant','pinyin','initials')) for i,r in enumerate(legacy)]
    public = [json.loads(line) for line in pinned(data/'labs/search/queries.jsonl', PUBLIC).splitlines()]
    public_labels = [dict(queryId=r['queryId'], familyId=r['familyId'], query=r['query'], group=r['group'],
                          itemIds=[i for i,g in r['grades'].items() if g>=2],
                          exact=r['positive'] and list(r['grades'].values()).count(3)==1) for r in public]
    terms = defaultdict(list)
    for filename in ('item','search_alias'):
        with (data/'business'/(filename+'.csv')).open(encoding='utf8', newline='') as f:
            for row in csv.DictReader(f):
                if filename=='item':
                    terms[int(row['item_id'])].append(word(row['title'],'title','en'))
                elif (row['scope'],row['generation'],row['deleted']) == ('synthetic_parallel_v1','g1','False'):
                    terms[int(row['item_id'])].append(word(row['norm'],row['kind'],row['locale']))
    fixtures = [document(item, *words) for item,words in terms.items()]
    holdout, labels = independent()
    train = training_terms()
    audit = audit_splits(regression=legacy, public=public, train=train[:500], tune=train[500:], holdout=labels)
    # 历史池内可存在多个相同别名，逐个对照独立池，不能把它们拆到新池。
    current = {normalized(w['text']) for d in holdout for w in d['words']}
    check(not current.intersection(normalized(w['text']) for d in docs+fixtures for w in d['words']))
    return audit, {'legacy':(docs,old_labels), 'public':(fixtures,public_labels), 'independent':(holdout,labels)}


def public_truth(labels):
    return [{k:q[k] for k in ('queryId','familyId','group','itemIds','exact')} for q in labels]


def write_pool(directory, docs, labels, revision):
    directory.mkdir(mode=0o700)
    snapshot = digest(docs)
    (directory/'inputs.json').write_bytes(encoded(dict(snapshot=snapshot)))
    (directory/'catalog.json').write_bytes(encoded(docs))
    with (directory/'queries.jsonl').open('wb') as f:
        for q in labels:
            row = {k:q[k] for k in ('queryId','familyId','group','query')}
            f.write(encoded(dict(row, snapshot=snapshot, locale='zh', approval='synthetic-lab',
                                 intent='match' if q['itemIds'] else 'empty', generation='g1'))+b'\n')
    with (directory/'judgments.jsonl').open('wb') as f:
        for q in labels:
            f.write(encoded(dict(queryId=q['queryId'], grades={str(d['itemId']):3 if str(d['itemId'])
                in q['itemIds'] else 0 for d in docs}, judgmentVersion='synthetic-v1', source='catalog',
                adjudication='synthetic'))+b'\n')
    meta = dict(snapshot=snapshot, revision=revision, groups=Counter(q['group'] for q in labels),
                truth=digest(public_truth(labels)), algorithm='title-relevance-v1', metrics=METRICS,
                files={n:hashlib.sha256((directory/n).read_bytes()).hexdigest()
                       for n in ('queries.jsonl','judgments.jsonl','catalog.json')},
                excluded=[], exactMissTolerance=0, deterministicFalseHitTolerance=0)
    (directory/'freeze.json').write_bytes(encoded(meta))
    return meta


def summarize_pool(labels, rows, arms):
    grouped = defaultdict(list)
    seen = set()
    index = {q['queryId']:q for q in labels}
    check(len(index)==len(labels))
    for row in rows:
        key, arm, items = row['queryId'], row['arm'], row['items']
        check(key in index and arm in arms and (key,arm) not in seen and type(row['us']) is int and row['us']>=0
              and row['status'] in ('ok','timeout','error','fallback','refused')
              and type(items) is list and len(set(items))==len(items)<=10
              and all(isinstance(i,str) and i.isdigit() for i in items)
              and (not items or row['status'] in ('ok','fallback')))
        seen.add((key,arm))
        q = index[key]
        grades = {i:3 if i in q['itemIds'] else 0 for i in q['itemIds']+items}
        result = score(grades, items) if q['itemIds'] else None
        for group in ('all', q['group']):
            grouped[arm,group].append((row, q, result))
    check(len(seen) == len(index)*len(arms))
    result = []
    for (arm,group), values in sorted(grouped.items()):
        times = sorted(r['us'] for r,_,_ in values)
        ok = [(r,q,s) for r,q,s in values if r['status'] in ('ok','fallback')]
        summary = dict(arm=arm, group=group, n=len(times), p95=times[ceil(.95*len(times))-1],
                       p99=times[ceil(.99*len(times))-1], empty=sum(not r['items'] for r,_,_ in ok),
                       falseHit=sum(bool(r['items']) for r,q,_ in ok if not q['itemIds']),
                       exactMiss=sum(r['items'][:1]!=q['itemIds'] for r,q,_ in values if q['exact']))
        for status in ('ok','fallback','timeout','error','refused'):
            summary[status] = sum(r['status']==status for r,_,_ in values)
        for subset in ('all','success'):
            scores = [s for r,_,s in values if s and (subset=='all' or r['status']=='ok')]
            summary[subset+'Positive'] = len(scores)
            for j,m in enumerate(METRICS):
                summary[subset+m] = mean(s[j] for s in scores) if scores else None
        result.append(summary)
    return result


# 由已冻结目录和独立标签生成，变化时必须重建、重新批准该输入，不能根据检索结果调标签。
POOL_PINS = {
    'legacy': ('bbed48c584a3c318fb04317cf6fbd4f15d4c437d0b9ced39f74c66cba0c3be7b',
               '0ff6933acf25c66f45eb3e0e867d49dce2059b85333316d4b2d21c324125580b'),
    'public': ('8345cdfe713190cfe99b8d9efd804e56835cc72dacec122fafab67352e7e4854',
               'f0ecc2dc993dac62b7391730930032d4c3f73586027dc02cb89b60a90c48e705'),
    'independent': ('014b926d1049d60e343ef41e9f4959993770b7e0f83fcc6380874ae0b7916610',
                    'f372a91a9a3b560547afaeb5bc21a46c268941d15531f8b56e49714f177ba2b7'),
}


ID_PINS = {
    'legacy':'77ea2fe1e8d4e6417d3aaa1840a3dbbac900ca16e1bc89a0445cd856463b709c',
    'public':'01280d87ce3429c238194b4eefbd5f048db9d6861272f0286d3514375e872f12',
    'independent':'2f4e73114a2405bd81f0dcfa70aaf3588346f7f1f7631d2dc57c6c94ddde1a33'
}


def holdout(root, resources, emit):
    data = Path(resources['data'])
    if not (data/'search-public').is_dir():
        emit('blocked', dict(reason='SEARCH_PUBLIC_POOL_MISSING'))
        return
    audit, groups = pools(data)
    (root/'split-audit.json').write_bytes(encoded(audit))
    freeze = {}
    for name,(docs,labels) in groups.items():
        meta = write_pool(root/name, docs, labels, resources['revision'])
        check((meta['snapshot'],meta['truth'])==POOL_PINS[name])
        freeze[name] = meta
    emit('ready',dict(audit=audit, freeze=freeze, train=TRAIN, official=False))
    label = owner(resources['runId'],'holdout')
    env, command = build(root, resources['m2'], label)
    results = {}
    with (root/'quality-by-group.csv').open('w',newline='') as f:
        for name,(docs,labels) in groups.items():
            directory = root/name
            with database(label) as (pg, container), (directory/'host.log').open('w') as log:
                subprocess.run([*command, 'holdout', directory], env=dict(env, **pg), check=True, timeout=600,
                               stdout=log, stderr=subprocess.STDOUT)
            raw = json.loads((directory/'raw.json').read_text())
            summary = summarize_pool(labels,raw['rows'],ARMS[:2])
            results[name] = dict(raw, container=container, truth=public_truth(labels), summary=summary,
                                 ids=sorted(str(d['itemId']) for d in docs))
            writer = csv.DictWriter(f,fieldnames=['pool',*summary[0]])
            if name=='legacy':
                writer.writeheader()
            writer.writerows(dict(pool=name,**row) for row in summary)
    emit('observed',results)


def verify_holdout(rows):
    ready, results = [r['data'] for r in rows]
    check(ready['train']==TRAIN and ready['official'] is False and set(results)==set(POOL_PINS)
          and len({r['container'] for r in results.values()})==3)
    for key,(families,queries) in dict(regression=(37,78),public=(340,451),train=(500,500),
                                       tune=(100,100),holdout=(320,360)).items():
        check(ready['audit'][key]==dict(families=families,uniqueQueries=queries))
    for key,(snapshot,truth) in POOL_PINS.items():
        raw = results[key]
        meta = ready['freeze'][key]
        head = raw['head']
        check(meta['revision']==rows[0]['binding']['revision'] and meta['snapshot']==snapshot==head['dataset']
              and meta['truth']==truth==digest(raw['truth']) and head['valid'] is head['active'] is True
              and head['approval']=='synthetic-lab' and head['tokenizer']=='title-grams-v1'
              and head['revision']==dict(legacy=78,public=9,independent=3)[key]
              and re.fullmatch('[a-f0-9]{64}',head['digest']) and head['digest']!=ZERO
              and re.fullmatch('[a-f0-9]{64}',raw['container']))
        allowed = set(raw['ids'])
        check(digest(raw['ids'])==ID_PINS[key] and all(set(row['items'])<=allowed for row in raw['rows']))
        summary = summarize_pool(raw['truth'],raw['rows'],ARMS[:2])
        check(summary==raw['summary'])
        for s in summary:
            if s['arm']=='lexical' and s['group']=='all':
                check(s['exactMiss']==s['falseHit']==0 and s['n']==s['ok'])
            if s['arm']=='english':
                check(s['n']==s['ok'])
    return 'PASS','SYNTHETIC_LEXICAL_VERIFIED'


def owner(run, case):
    return 'rxsearch-'+digest([run, case])[:20]


def docker(*args, env=None):
    return subprocess.run(['docker', *args], timeout=35, capture_output=True, text=True,
                          check=True, env=env).stdout.strip()


def remaining_case(resources, rows):
    label = owner(resources['runId'], rows[0]['binding']['case'])
    ids = docker('ps', '-aq', '--no-trunc', '--filter', 'label=rx.search='+label).splitlines()
    procs = subprocess.run(['pgrep', '-f', label], timeout=5, capture_output=True, text=True)
    check(procs.returncode in (0, 1))
    return ids+procs.stdout.splitlines()


@contextmanager
def database(label, image='postgres:16-alpine'):
    """仅允许新建随机口令、回环动态端口、内存数据卷的本批数据库。"""
    password = secrets.token_hex(24)
    container = docker('run', '-d', '--pull=never', '--label', 'rx.search='+label,
                       '--tmpfs', '/var/lib/postgresql/data', '-p', '127.0.0.1::5432',
                       '-e', 'POSTGRES_PASSWORD', image, env=dict(os.environ, POSTGRES_PASSWORD=password))
    check(re.fullmatch('[a-f0-9]{64}', container))
    try:
        port = docker('port', container, '5432/tcp')
        check(re.fullmatch(r'127\.0\.0\.1:\d+', port))
        for _ in range(100):
            try:
                docker('exec', container, 'pg_isready', '-h', '127.0.0.1', '-U', 'postgres')
                break
            except subprocess.CalledProcessError:
                time.sleep(.2)
        else:
            raise RuntimeError('隔离库未就绪')
        yield dict(PGHOST='127.0.0.1', PGPORT=port.split(':')[1], PGUSER='postgres',
                   PGDATABASE='postgres', PGPASSWORD=password), container
    finally:
        docker('rm', '-fv', container)


def build(directory, m2, label, source='Batch2SearchHost'):
    env = {k: v for k, v in os.environ.items() if k in ('HOME', 'TMPDIR', 'PATH', 'USER', 'LANG', 'JAVA_HOME')}
    env['MAVEN_OPTS'] = '-XX:ActiveProcessorCount=2 -Xmx1g'
    modules = ['recsys-rec-engine', 'recsys-offline']
    sources = [PROJECT/'scripts/Batch2SearchHost.java']
    if source=='Batch2ImageHost':
        modules.append('recsys-gateway')
        sources.append(PROJECT/'scripts/Batch2ImageHost.java')
    with (directory/'build.log').open('w') as out:
        subprocess.run(['mvn', '-o', '-B', '-Dmaven.repo.local='+str(m2), '-Dsearch.owner='+label,
                        '-pl', ','.join(modules), '-am', 'test-compile', 'dependency:build-classpath',
                        '-Dmdep.outputFile=target/search-deps.txt', '-DincludeScope=test'],
                       stdout=out, stderr=subprocess.STDOUT, cwd=PROJECT, env=env, timeout=480, check=True)
        cp = [str(directory)]
        for module in modules:
            target = PROJECT/module/'target'
            cp.extend([str(target/'test-classes'), str(target/'classes'),
                       (target/'search-deps.txt').read_text().strip()])
        deps = os.pathsep.join(cp)
        subprocess.run(['javac', '-J-Dsearch.owner='+label, '-proc:none', '-cp', deps, '-d', directory,
                        *sources], stdout=out, stderr=subprocess.STDOUT,
                       cwd=PROJECT, env=env, timeout=60, check=True)
    return env, ['java', '-XX:ActiveProcessorCount=2', '-Xmx2g', '-Dsearch.owner='+label,
                 '-cp', deps, 'com.recsys.recengine.personal.'+source]


@contextmanager
def redis_service(label):
    cid = docker('run','-d','--pull=never','--label','rx.search='+label,'--tmpfs','/data',
                 '-p','127.0.0.1::6379','redis:7-alpine')
    check(re.fullmatch('[a-f0-9]{64}',cid))
    try:
        port = docker('port',cid,'6379/tcp')
        check(re.fullmatch(r'127\.0\.0\.1:\d+',port))
        for _ in range(60):
            try:
                if docker('exec',cid,'redis-cli','ping')=='PONG':
                    break
            except subprocess.CalledProcessError:
                pass
            time.sleep(.2)
        else:
            raise RuntimeError('隔离限流服务未就绪')
        yield port.split(':')[1],cid
    finally:
        docker('rm','-fv',cid)


def suggestion_inputs():
    docs, labels = independent()
    by_id = {str(d['itemId']):d for d in docs}
    cases, selected = {}, [document(10, word('海上灯塔'),word('海上灯塔','alias'),
                                   word('私密片名','alias',suggest=False))]
    for q in labels:
        group = q['group']
        if not q['itemIds'] or group in cases:
            continue
        selected.extend(by_id[i] for i in q['itemIds'])
        target = next(w['text'] for w in by_id[q['itemIds'][0]]['words']
                      if normalized(q['query'])==normalized(w['text']))
        cases[group] = dict(group=group,target=target,prefix=target[:-1])
    return selected,list(cases.values())


def personal_case(case,root,resources,emit):
    label = owner(resources['runId'],case)
    if case=='ime':
        if not all((PROJECT/'console/node_modules'/n).is_dir() for n in ('playwright','esbuild')):
            emit('blocked',dict(reason='SEARCH_BROWSER_MISSING'))
            return
        env = {k:v for k,v in os.environ.items() if k in ('PATH','HOME','USER','LANG','TMPDIR','PLAYWRIGHT_BROWSERS_PATH')}
        emit('ready',dict(transport='fixture',browser='chromium'))
        with (root/'browser.log').open('w') as log:
            result = subprocess.run(['node',PROJECT/'scripts/test_batch2_search.cjs',label],env=env,cwd=PROJECT,
                                    timeout=90,stdout=subprocess.PIPE,stderr=log,check=True)
        emit('observed',json.loads(result.stdout))
        return
    docs, cases = suggestion_inputs()
    (root/'catalog.json').write_bytes(encoded(docs))
    (root/'inputs.json').write_bytes(encoded(dict(snapshot=digest(docs))))
    (root/'prefixes.json').write_bytes(encoded(cases))
    env, command = build(root,resources['m2'],label)
    with database(label) as (pg,cid), redis_service(label) as (port,rid), (root/'host.log').open('w') as log:
        subprocess.run([*command,case,root],env=dict(env,**pg,REDIS_PORT=port),timeout=150,
                       stdout=log,stderr=subprocess.STDOUT,check=True)
        data = json.loads((root/'suggestions.json').read_text())
        identity = dict(target=rid,postgres=cid,transport='MockMvc',snapshot=digest(docs))
        if case=='race':
            for phase in ('ready','fault','observed','disabled','recovered'):
                emit(phase,dict(identity,**data[phase]))
        else:
            emit('ready',identity)
            emit('observed',data)


def verify_personal(case,rows):
    ready, actual = (r['data'] for r in rows[:2])
    if case=='ime':
        check(ready==dict(transport='fixture',browser='chromium')
              and actual['composing']==actual['debounce']==[0,0,0] and actual['selected']==[True,1,0,0]
              and actual['undo'] is actual['latest'] is True and actual['blur']==0
              and actual['beforeSubmit'][1:]==[0,0] and actual['beforeSubmit'][0]>=4
              and actual['submitted']==[['SEARCH',True,10]] and actual['editable']==[True,True,0]
              and actual['switched'][0]==0 and actual['switched'][2:]==[1,1])
        return 'PASS','IME_COMPONENT_VERIFIED'
    docs, cases = suggestion_inputs()
    check(ready['transport']=='MockMvc' and ready['target']!=ready['postgres'] and ready['snapshot']==digest(docs)
          and all(re.fullmatch('[a-f0-9]{64}',ready[field]) for field in ('target','postgres')))
    zero = dict(deliveries=0,snapshots=0,attempts=0)
    if case=='suggest':
        check(actual['before']==actual['after']==zero and actual['revoked']==403
              and actual['afterSubmit']==dict(deliveries=2,snapshots=1,attempts=2))
        for name in ('blank','long','small','large'):
            check(actual[name]['status']==400 and actual[name]['count']==0)
        for name in ('short','denied','blocked','private','expired','empty','duplicate','correction','corrected',
                     *(entry['group'] for entry in cases)):
            result = actual[name]
            check(result['status']==200 and result['invalid']==0)
            if name not in ('empty','corrected'):
                check(result['version']=='g1/1' and len(result['kinds'])==result['count'])
            if name in ('short','denied','blocked','private','expired','empty'):
                check(result['count']==result['exact']==0)
            else:
                check(1<=result['exact']<=result['count']<=6)
        check(actual['duplicate']['count']==1 and actual['correction']['kinds']==['correction'])
        return 'PASS','SUGGESTIONS_VERIFIED'
    check(case=='race' and len(rows)==5)
    _,fault,observed,disabled,recovered = [r['data'] for r in rows]
    check(ready['initial']==ready['reset']==recovered['status']==200 and ready['revoked']==403
          and ready['afterRace']==zero and ready['slots']==ready['stillBusy']==2 and ready['timeoutMs']>=450
          and ready['timeout']==[503,503] and all(ready[name]==503 for name in
          ('switched','withdrawn','preference','inFlight','exhausted'))
          and fault['clientRunning'] is False and observed['status']==503 and disabled['clientRunning'] is True)
    for name,max_count in [('suggestionWindow',8),('deliveryWindow',4)]:
        runs = ready[name]
        check(1<=len(runs)<=3 and 0<runs[-1]['elapsed']<1000 and runs[-1]['counter']==str(max_count+1)
              and runs[-1]['statuses']==[200]*max_count+[429])
        check(all(r['elapsed']>=1000 or r['counter']!=str(max_count+1) for r in runs[:-1]))
    return 'PASS','SUGGESTION_RACES_VERIFIED'


BGE = {'model.onnx':'2a8173184ec45ef297361ad784f6ee77196ffb8c08641b3276924c154f63dfb5',
       'vocab.txt':'07eced375cec144d27c900241f3e339478dec958f92fddbc551f295c992038a3'}
SPACE = '/'.join([*BGE.values(),'cls','true','256'])


def compare_report(labels, rows, name):
    summary = summarize_pool(labels,rows,ARMS)
    stats = {}
    index = {q['queryId']:q for q in labels}
    order = {}
    scores = []
    for i,row in enumerate(rows):
        q = index[row['queryId']]
        family = q['familyId']
        shift = order.setdefault(family,len(order)%5)
        check(row['arm']==ARMS[(shift+i)%5] and row['queryId']==labels[i//5]['queryId'])
        check(row['cold']==(name=='normal' and i<5))
        if row['status'] in ('ok','fallback'):
            if row['arm'] in ('english','semantic'):
                check(row['routes']==[row['arm']])
            else:
                lex,sem,pair = row['routes']
                check(all(x in ('OK','FAILED','TIMEOUT','OFF','REJECTED') for x in (lex,sem,pair)))
                check(('OK' in (lex,sem)) and (sem=='OFF')==(row['arm']=='lexical')
                      and (pair=='OFF' or row['arm']=='rerank') and row['model']==(pair=='OK'))
                wanted = 'search-v1+lex'+('+sem' if row['arm']!='lexical' else '')+('+pair' if pair!='OFF' else '')
                served = 'search-v1'+''.join('+'+k for k,status in zip(('lex','sem','pair'),(lex,sem,pair)) if status=='OK')
                check((row['wanted'],row['served'])==(wanted,served)
                      and (row['status']=='ok')==(wanted==served) and len(row['items'])==len(row['ranks']))
                rr = []
                for item,(l,s) in zip(row['items'],row['ranks']):
                    check(type(l) is type(s) is int and 0<=l<=100 and 0<=s<=100 and l+s>0
                          and (lex=='OK' or not l) and (sem=='OK' or not s))
                    if q['group'] in ('year','wrong-year'):
                        check(l>0)
                    rr.append((-(1/(60+l) if l else 0)-(.8/(60+s) if s else 0),int(item)))
                if not row['model']:
                    check(rr==sorted(rr))
        scores.append(dict(row,snapshot='fixed'))
    # 稀疏真值中未匹配项全部是已标注的 0，不能把未知物品当成 0。
    universe = {item for row in rows for item in row['items']}
    pool = [dict(q,positive=bool(q['itemIds']),snapshot='fixed',
                 grades={i:3 if i in q['itemIds'] else 0 for i in universe.union(q['itemIds'])}) for q in labels]
    metrics = evaluate(pool,scores)
    for arm in ARMS:
        sample = [r for r in rows if r['arm']==arm]
        stats[arm] = dict(model=sum(bool(r.get('model')) for r in sample),
                          cold=[r['us'] for r in sample if r['cold']],
                          warmP95=sorted(r['us'] for r in sample if not r['cold'])[ceil(sum(not r['cold'] for r in sample)*.95)-1])
    return dict(groups=summary, comparisons=metrics['comparisons'], coverage=stats)


def ablation(root,resources,emit):
    data = Path(resources['data'])
    python = Path(os.getenv('BATCH2_SEARCH_PYTHON',''))
    if not python.is_absolute() or not python.is_file() or not (data/'search-public').is_dir() or not (data/'bge').is_dir():
        emit('blocked',dict(reason='SEARCH_ARTIFACTS_REQUIRED'))
        return
    for filename,pin in BGE.items():
        pinned(data/'bge'/filename,pin)
    audit,groups = pools(data)
    label = owner(resources['runId'],'ablation')
    env,command = build(root,resources['m2'],label)
    emit('ready',dict(space=SPACE, training=TRAIN, normal=[700,500,75],diagnostic=[2500,2000,300],
                      threshold=.64, weights=[1,.8],limit=100, head=32, scope='test',
                      omitted='LEGACY_NO_VECTOR_AUTHORIZATION', audit=audit))
    results = {}
    for key in ('public','independent'):
        docs,labels = groups[key]
        directory = root/key
        meta = write_pool(directory,docs,labels,resources['revision'])
        check((meta['snapshot'],meta['truth'])==POOL_PINS[key])
        with (directory/'training.log').open('w') as log:
            subprocess.run([python,'-B',PROJECT/'recsys-offline/train/train_search_pairs.py','--scope','test',
                            '--dataset',meta['snapshot'],'--bundle',directory/'pair'],
                           env=dict(env,OMP_NUM_THREADS='1',MKL_NUM_THREADS='1'),cwd=directory,
                           stdout=log,stderr=subprocess.STDOUT,timeout=360,check=True)
        pair = (directory/'pair/pair.json').read_bytes()
        (directory/'inputs.json').write_bytes(encoded(dict(snapshot=meta['snapshot'],model=hashlib.sha256(pair).hexdigest())))
        with database(label,'pgvector/pgvector:pg16') as (pg,cid), (directory/'host.log').open('w') as log:
            subprocess.run([*command,'ablation',directory],env=dict(env,**pg,BGE_MODEL=str(data/'bge/model.onnx'),
                            BGE_VOCAB=str(data/'bge/vocab.txt')),timeout=1200,check=True,stdout=log,stderr=subprocess.STDOUT)
        raw = json.loads((directory/'arms.json').read_text())
        raw.update(container=cid,truth=public_truth(labels),manifest=json.loads(pair),ids=sorted(str(d['itemId']) for d in docs))
        with (directory/'arms.jsonl').open('wb') as stream:
            for name in ('normal','diagnostic'):
                for row in raw[name]:
                    stream.write(encoded(dict(row,snapshot=meta['snapshot'],budget=name))+b'\n')
        results[key] = raw
    emit('observed',results)


def compare_case(root,resources,emit):
    # 只允许同一封存批次下已经通过的消融结果；不接受来自外部的替代排名。
    directory = root.parents[1]/'ablation'/'1'
    path = directory/'events.jsonl'
    if not path.is_file() or not (directory/'result.json').is_file():
        emit('blocked',dict(reason='SAME_RUN_ABLATION_REQUIRED'))
        return
    result = json.loads((directory/'result.json').read_text())
    check(result['status']=='PASS' and result['runId']==resources['runId']
          and result['revision']==resources['revision'] and result['case']=='ablation')
    lines = pinned(path,result['eventsSha256']).splitlines()
    source = [json.loads(line) for line in lines]
    check([r['stage'] for r in source]==['begin','ready','observed','closed']
          and all(r['binding']['runId']==resources['runId'] for r in source))
    emit('ready',dict(source=result['eventsSha256'],config=source[1]['data'],draws=2000,seed=20261230))
    values = source[2]['data']
    reports = {}
    with (root/'paired-deltas.csv').open('w',newline='') as f:
        w = csv.writer(f)
        w.writerow(['pool','budget','contrast','metric','queries','families','delta','p025','p975'])
        for name,raw in values.items():
            reports[name] = {}
            for budget in ('normal','diagnostic'):
                report = compare_report(raw['truth'],raw[budget],budget)
                reports[name][budget] = report
                for contrast,metrics in report['comparisons'].items():
                    for metric,row in metrics.items():
                        w.writerow([name,budget,contrast,metric,row['n'],row['families'],
                                    row.get('delta'),*(row['interval'] or [None,None])])
    emit('observed',dict(values=values,reports=reports))


def budget_case(root,resources,emit):
    label = owner(resources['runId'],'budget')
    docs = [document(10,word('海上')),document(11,word('海上公园')),document(12,word('海岛'))]
    (root/'catalog.json').write_bytes(encoded(docs))
    (root/'inputs.json').write_bytes(encoded(dict(snapshot=digest(docs))))
    env,command = build(root,resources['m2'],label)
    with database(label) as (pg,cid), (root/'host.log').open('w') as log:
        subprocess.run([*command,'budget',root],env=dict(env,**pg),timeout=150,
                       stdout=log,stderr=subprocess.STDOUT,check=True)
        raw = json.loads((root/'budget.json').read_text())
        for stage in ('ready','fault','observed','disabled','recovered'):
            emit(stage,dict(target=cid,**raw[stage]))


def verify_budget(rows):
    ready,fault,observed,disabled,restored = [r['data'] for r in rows]
    golden = ['10','11','12']
    check(fault['active']==2 and disabled['active']==0)
    for row in (ready,restored['result']):
        check(row['status']=='ok' and row['routes']==['OK','OK','OFF'] and row['items']==golden
              and row['ranks']==[[1,3],[2,2],[0,1]])
    for row in (fault['first'],fault['second']):
        check(row['status']=='fallback' and row['us']>=499000 and row['routes']==['OK','TIMEOUT','OFF']
              and row['items']==['10','11'])
    check(observed['saturated']['routes']==['OK','REJECTED','OFF']
          and observed['saturated']['items']==['10','11'])
    for key in ('year','both'):
        check(observed[key]['status']=='error' and not observed[key]['items'])
    check(observed['version']['routes']==['FAILED','OK','OFF'] and observed['version']['items']==['12','11','10'])
    for key in ('nan','short'):
        check(observed[key]['status']=='fallback' and observed[key]['items']==golden
              and observed[key]['routes']==['OK','OK','FAILED'])
    return 'PASS','PIPELINE_BUDGET_VERIFIED'


def verify_ablation(case,rows):
    ready,raw = [r['data'] for r in rows]
    if case=='compare':
        check(ready['draws']==2000 and ready['seed']==20261230 and re.fullmatch('[a-f0-9]{64}',ready['source']))
        ready,raw,reports = ready['config'],raw['values'],raw['reports']
    check(ready['space']==SPACE and ready['training']==TRAIN and ready['normal']==[700,500,75]
          and ready['diagnostic']==[2500,2000,300] and ready['threshold']==.64 and ready['weights']==[1,.8]
          and ready['limit']==100 and ready['head']==32 and ready['scope']=='test'
          and ready['omitted']=='LEGACY_NO_VECTOR_AUTHORIZATION' and set(raw)=={'public','independent'})
    for key,group in raw.items():
        snapshot,truth = POOL_PINS[key]
        expected = hashlib.sha256(('title-genres-v1/mean-positive-v2/'+SPACE+'/test/'+snapshot+'/1537799250').encode()).hexdigest()
        check(group['head']['dataset']==snapshot==group['manifest']['dataset'] and group['head']['active'] is True
              and group['head']['valid'] is True and group['head']['tokenizer']=='title-grams-v1'
              and group['head']['revision']==dict(public=9,independent=3)[key]
              and group['manifest']['trainingFamilies']==500 and group['manifest']['heldoutFamilies']==100
              and .95<=group['manifest']['correct']<=1
              and group['space']==SPACE and group['vector']==expected and group['model']==digest(group['manifest'])
              and group['manifest']['source']=='SANDBOX' and group['manifest']['scope']=='test'
              and digest(group['truth'])==truth and digest(group['ids'])==ID_PINS[key]
              and group['coverage']==len(group['ids']))
        allowed = set(group['ids'])
        for budget in ('normal','diagnostic'):
            values = group[budget]
            check(all(set(r['items'])<=allowed for r in values))
            report = compare_report(group['truth'],values,budget)
            check(report['coverage']['rerank']['model']>0)
            if case=='compare':
                check(report==reports[key][budget])
    return 'PASS','SYNTHETIC_ABLATION_VERIFIED' if case=='ablation' else 'PAIRED_REPLAY_VERIFIED'


def run_case(key, root, resources, emit):
    check(key in SCENARIOS)
    case = key.split('/')[1]
    if key.startswith('40/'):
        return {'ablation':ablation, 'budget':budget_case,'compare':compare_case}[case](root,resources,emit)
    if key.startswith('39/'):
        return personal_case(case,root,resources,emit)
    if case=='holdout':
        return holdout(root,resources,emit)
    label = owner(resources['runId'], case)
    pins = dictionary_inputs(root)
    (root/'inputs.json').write_bytes(encoded(pins))
    env, command = build(root, resources['m2'], label)
    with database(label) as (pg, container), (root/'host.log').open('w') as log:
        subprocess.run([*command, case, root], env=dict(env, **pg), check=True, timeout=360,
                       stdout=log, stderr=subprocess.STDOUT)
        events = json.loads((root/'dictionary-diff.json').read_text())
        for stage in ('ready', 'fault', 'observed', 'disabled', 'recovered'):
            emit(stage, dict(target=container, **events[stage]))


def verify_case(spec, rows):
    """依据事务中断前后的原始水位、内容和排名复核，拒绝只提供故障标记。"""
    try:
        case = rows[0]['binding']['case']
        if case in ('ablation','budget','compare'):
            try:
                return verify_budget(rows) if case=='budget' else verify_ablation(case,rows)
            except (ValueError, KeyError, TypeError, IndexError):
                return 'FAIL','SEARCH_ABLATION_MISMATCH'
        if case in ('suggest','ime','race'):
            try:
                return verify_personal(case,rows)
            except (ValueError, KeyError, TypeError, IndexError):
                return 'FAIL','SUGGESTIONS_MISMATCH'
        if case=='holdout':
            try:
                return verify_holdout(rows)
            except (ValueError, KeyError, TypeError, IndexError):
                return 'FAIL','HOLDOUT_MISMATCH'
        check(rows[0]['binding']['case'] == 'dictionary')
        ready, fault, read, disabled, recovered = [r['data'] for r in rows]
        pins = dictionary_inputs()
        check(re.fullmatch('[0-9a-f]{64}', ready['target']) and ready['inputs'] == pins)
        check(ready['inactive'] == 'IllegalStateException' and ready['batchSizes'] == [500, 1]
              and ready['maxWords'] == 32 and ready['reject'] == {k: 'PublicErrorException'
                  for k in ('overflow','tooManyWords','conflict','gap','wrong')})
        full = dict(revision=2, digest=pins['last'], documents=501, words=533, deleted=0, cleared=0)
        check(ready['full'] == ready['retry'] == read['after'] == full)
        check(ready['ranks'] == read['ranks'] == [[1], [1], [], [2], []])
        check(fault['sqlState'] == '57P01' and fault['trigger'] == 1 and disabled['trigger'] == 0)
        check(recovered['changed'] == recovered['retry'] == dict(
            revision=3, digest=pins['delta'], documents=501, words=531, deleted=1, cleared=3))
        check(recovered['ranks'] == [[], [], [], [], [1]] and recovered['oldBatch'] == 'PublicErrorException'
              and recovered['revoked'] == 'IllegalStateException' and recovered['oldDigest'] == pins['old'])
        return 'PASS', 'DICTIONARY_REPLAY_VERIFIED'
    except (ValueError, KeyError, TypeError, IndexError):
        return 'FAIL', 'DICTIONARY_EVIDENCE_MISMATCH'


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('queries', type=Path)
    parser.add_argument('arms', type=Path)
    parser.add_argument('--history', type=Path,
                        help='启封前的隔离清单 JSON，键为 regression/train/tune，值为各分区的意图列表')
    args = parser.parse_args()
    queries = [json.loads(line) for line in args.queries.read_text().splitlines()]
    if args.history:
        history = json.loads(args.history.read_text())
        check(set(history) == {'regression', 'train', 'tune'})
        audit_splits(**history, evaluation=queries)
    print(json.dumps(evaluate(queries, map(json.loads, args.arms.read_text().splitlines())),
                     allow_nan=False, sort_keys=True))
