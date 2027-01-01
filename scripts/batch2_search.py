"""38/40 合成全标注池离线比较。拒绝缺臂、混用快照和未标注物品。"""
import argparse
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
                        PROJECT/'scripts'/(source+'.java')], stdout=out, stderr=subprocess.STDOUT,
                       cwd=PROJECT, env=env, timeout=60, check=True)
    return env, ['java', '-XX:ActiveProcessorCount=2', '-Xmx1g', '-Dsearch.owner='+label,
                 '-cp', deps, 'com.recsys.recengine.personal.'+source]


def run_case(key, root, resources, emit):
    check(key in SCENARIOS)
    case = key.split('/')[1]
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
