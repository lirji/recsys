"""在训练虚拟环境复算原行为、训练样本、线上特征和热榜。仅生成预演清单。

root 由 DatasetFeaturesPostgresTest.exportReadOnlyRehearsal 创建，parallel/ 由
DatasetBehaviorProbe 独立生成。用 check_local_recall.py 导出 recall/，用
check_local_serving.py 分别给 generations.json 中的前一代和当前代导出 previous/、current/。
两者共同使用已独立验证的 BGE 版本。derived.dump 为对应隔离库的 pg_dump -Fc 备份。
pins 是以 project 为根的 sha256sum 来源清单，其摘要和行为摘要均由交接方提供。
首次封存前须从备份实际恢复核验。复查传 --verify，传 --s2 时逐字段对照 business.snapshot，
水位未配置时保留 UNCONFIGURED，匹配亦不升级为正式输入。
"""
import argparse
import csv
import hashlib
import itertools
import json
import math
import time
import uuid
from collections import Counter, defaultdict
from datetime import datetime, timezone
from pathlib import Path

ORDER = ['item_pop_norm', 'item_avg_rating', 'user_act_norm', 'user_avg_rating', 'user_cat_affinity']
TTL = 900
MANIFEST_LIFE = 7 * 86400 - 3600
AGE_LIMIT = 6 * 86400
COLUMNS = 'id user_id item_id action value scene bucket ts position exposure_id'.split()


def require(ok, reason):
    if not ok:
        raise ValueError(reason)


def sha(data):
    return hashlib.sha256(data).hexdigest()


def digest(path, max_mb=128):
    require(path.is_file() and not path.is_symlink() and 0 < path.stat().st_size <= max_mb << 20, path.name)
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def rows(path):
    with path.open(encoding='utf8', newline='') as stream:
        yield from csv.DictReader(stream)


def encode(value):
    return json.dumps(value, sort_keys=True, ensure_ascii=False, separators=(',', ':'), allow_nan=False).encode()


def business(root, expected):
    """复现 PostgreSQL row_to_json 的固定列顺序、空值和时间精度。每个源 ID 只计一次。"""
    fingerprint = hashlib.sha256()
    actions = Counter()
    ratings = []
    last = 0
    meta = json.loads((root / 'manifest.json').read_bytes())
    cutoff = meta['anchor_utc']
    latest = datetime.min
    limit = datetime.fromisoformat(cutoff.replace('Z', '+00:00'))
    categories = {int(r['item_id']): r['category'] for r in rows(root / 'item.csv')}
    users = {int(r['user_id']) for r in rows(root / 'app_user.csv')}
    for raw in rows(root / 'user_behavior.csv'):
        require(set(raw) == set(COLUMNS), '行为列')
        row = {k: raw[k] or None for k in COLUMNS}
        for k in ('id', 'user_id', 'item_id', 'position'):
            if row[k] is not None:
                row[k] = int(row[k])
        if row['value'] is not None:
            value = float(row['value'])
            row['value'] = int(value) if value.is_integer() else value
        ts = datetime.fromisoformat(row['ts'])
        require(ts.tzinfo is None and ts.replace(tzinfo=timezone.utc) <= limit, '行为截点')
        latest = max(latest, ts)
        row['ts'] = ts.isoformat().rstrip('0') if ts.microsecond else ts.isoformat()
        require(row['id'] > last and row['item_id'] in categories and row['user_id'] in users, '行为范围')
        last = row['id']
        actions[row['action']] += 1
        if row['action'] == 'RATING':
            require(row['value'] in [n / 2 for n in range(1, 11)], '评分')
            ratings.append((row['user_id'], row['item_id'], float(row['value'])))
        line = json.dumps(row, ensure_ascii=False, separators=(',', ':'), allow_nan=False)
        fingerprint.update(hashlib.sha256(line.encode()).digest())
    require(ratings, '无评分')
    require(last and fingerprint.hexdigest() == expected, '行为快照变更，须按新水位重建')
    indexes = {}
    for kind, allowed in [('item', categories), ('user', users)]:
        path = root / (kind + '_embedding.csv')
        members = set()
        for r in rows(path):
            key = int(r[kind + '_id'])
            vector = json.loads(r['embedding'])
            require(key in allowed and key not in members and len(vector) == 768 and
                    all(map(math.isfinite, vector)) and any(vector), '向量成员或维度')
            require(r.get('model', 'synthetic_parallel_v1') == 'synthetic_parallel_v1', '向量空间')
            members.add(key)
        require(members, '空向量')
        indexes[kind] = dict(count=len(members), sha256=digest(path), absent=sorted(set(allowed) - members))
    files = {p.name: digest(p) for p in (root / 'app_user.csv', root / 'item.csv', root / 'user_behavior.csv')}
    require(meta['scope'] == 'synthetic_parallel_v1' and actions == meta['actions'] and
            sum(actions.values()) == meta['rows']['user_behavior'], '业务快照不匹配')
    for name, pin in {**files, **{k + '_embedding.csv': v['sha256'] for k, v in indexes.items()}}.items():
        require(meta['sha256'][name] == pin, '业务清单摘要不匹配')
    snapshot = dict(source=meta['scope'], sha256=expected, rows=sum(actions.values()), upper=last,
                    latest=latest.isoformat() + 'Z', cutoff=cutoff, revisions='UNCONFIGURED',
                    deletions='UNCONFIGURED')
    return dict(snapshot=snapshot, actions=actions, files=files, vectorSpace='synthetic_parallel_v1',
                dimensions=768, indexes=indexes, featureReference=aggregate(ratings, categories, ratings[0][0],
                sorted({i for _, i, _ in ratings})[:5]))


def rounded(x):
    return math.floor(x * 10000 + .5) / 10000


def aggregate(ratings, categories, user, candidates):
    """与 JVM 独立聚合每一列。训练评分代理仅高星进入榜单，曝光和点击不作为评分。"""
    items, users = defaultdict(list), defaultdict(list)
    profile = defaultdict(lambda: defaultdict(list))
    hot = Counter()
    for u, i, r in ratings:
        items[i].append(r)
        users[u].append(r)
        profile[u][categories[i]].append(r)
        if 4 <= r <= 5:
            hot[i] += r
    h = hashlib.sha256()
    features = {}
    for kind, groups in [('item', items), ('user', users)]:
        scale = math.log1p(max(map(len, groups.values())))
        for key, values in sorted(groups.items()):
            avg = sum(values) / len(values)
            norm = math.log1p(len(values)) / scale
            if kind == 'item':
                var = max(0., sum(x*x for x in values) / len(values) - avg*avg)
                fields = dict(item_avg_rating=avg, item_pop_norm=norm, item_rating_cnt=len(values),
                              item_rating_std=math.sqrt(var))
            else:
                fields = dict(user_avg_rating=avg, user_act_norm=norm)
                for cat, scores in profile[key].items():
                    fields['catavg:' + cat] = sum(scores) / len(scores)
                    fields['catcnt_norm:' + cat] = math.log1p(len(scores)) / scale
                    fields['catratio:' + cat] = len(scores) / len(values)
            h.update(f'feat:{kind}:{key}\n'.encode())
            fields = {k: rounded(v) for k, v in fields.items()}
            features[kind, key] = fields
            for k, v in sorted(fields.items()):
                # 四位舍入后唯一需要指数表示的是 [0.0001,0.0009]，与 Double.toString 一致。
                text = f'{round(v*10000)}.0E-4' if 0 < v < .001 else str(v)
                h.update(f'{len(k)}:{k}={text}\n'.encode())
    for i, score in sorted(hot.items()):
        h.update(f'hot/{i}/{score}\n'.encode())
    u = features['user', user]
    matrix = []
    for key in candidates:
        item = features['item', key]
        avg = u['user_avg_rating']
        matrix.append(dict(item=key, category=categories[key], values=[item['item_pop_norm'],
                      item['item_avg_rating']/5, u['user_act_norm'], avg/5,
                      u.get('catavg:' + categories[key], avg)/5]))
    return dict(rows=len(ratings), items=len(items), users=len(users), hot=len(hot),
                sha256=h.hexdigest(), user=user, candidates=matrix,
                leaderboard=sorted(hot.items(), key=lambda x: (x[1], str(x[0])), reverse=True))


def sample_check(directory, events, categories):
    """按旧契约的随机流和全局时间窗逐条重建正负样本。相同秒的行为不得互作历史。"""
    items = sorted(categories)
    events.sort(key=lambda e: e[0])  # 稳定排序保留文件行号
    split = events[len(events) * 4 // 5][0]
    blocked = defaultdict(set)
    history = defaultdict(lambda: [0, 0.])
    scale = math.log1p(2**31 - 1)
    state = 42 ^ 0x5DEECE66D

    def start():
        nonlocal state
        while True:
            state = (state * 0x5DEECE66D + 11) % (1 << 48)
            bits = state >> 17
            if len(items).bit_count() == 1:
                return bits * len(items) >> 31
            if bits - bits % len(items) + len(items) <= 2**31:
                return bits % len(items)

    def stats(key, fallback=3.5):
        n, total = history[key]
        return rounded(math.log1p(n)/scale), rounded(total/n) if n else fallback

    def samples():
        row = 0
        for ts, group in itertools.groupby(events, key=lambda e: e[0]):
            batch = list(group)
            for _, u, i, _ in batch:
                blocked[u].add(i)
            for _, u, i, value in batch:
                part = row // 2048
                row += 1
                if value < 4:
                    continue
                pos = start()
                negatives = (items[(pos+j) % len(items)] for j in range(len(items)))
                choices = itertools.islice((k for k in negatives if k not in blocked[u]), 2)
                activity, avg = stats(('user', u))
                for k in [i, *choices]:
                    category = categories[k]
                    pop, mean = stats(('item', k))
                    affinity = stats((u, category), avg)[1]
                    yield (part, int(k == i), u, k, category, pop, mean/5, activity, avg/5,
                           affinity/5, 'train' if ts < split else 'valid')
            for _, u, i, value in batch:
                for key in [('user', u), ('item', i), (u, categories[i])]:
                    history[key][0] += 1
                    history[key][1] += value

    parts = [directory / f'samples-{n}.csv' for n in range(math.ceil(len(events)/2048))]
    require(set(parts) == set(directory.glob('samples-*.csv')), '训练分片缺失或多余')
    actual = Counter()
    expected = samples()
    for part, path in enumerate(parts):
        with path.open(encoding='utf8', newline='') as stream:
            reader = csv.reader(stream)
            require(next(reader) == ['label', 'user_id', 'item_id', 'category', *ORDER, 'split'], '训练列序')
            for r in reader:
                require(len(r) == 10 and (part, int(r[0]), int(r[1]), int(r[2]), r[3], *map(float, r[4:9]), r[9])
                        == next(expected, None), '训练样本、时间切分或列值不符')
                actual[r[9]] += 1
    require(next(expected, None) is None, '样本缺行')
    return dict(split=split, counts=actual, parts={p.name: digest(p) for p in parts})


def generations(members, reference, dataset, cutoff, now, namespace='local48'):
    if namespace == 'parallel':
        require(len(members) == 1, '业务范围只读取本次封存的单代')
    else:
        require(len(members) == 2 and members[0]['release'] != members[1]['release'], '新旧代混用')
    manifest = '|'.join(map(str, ['v2', dataset, cutoff, *(reference[k] for k in
                          ['rows', 'items', 'users', 'hot', 'sha256'])]))
    for member in members:
        scope, generation = member['release'].split(':')
        require(scope == namespace and str(uuid.UUID(generation)) == generation, '范围或代号错误')
        require(member['manifest'] == manifest, '特征、删除传播或榜单不一致')
        created = member['expires'] - MANIFEST_LIFE
        require(created <= now and now + TTL < created + AGE_LIMIT, '不足巡检窗口或有效期异常')


def vector_space(bge, dataset, cutoff):
    model, vocab = digest(bge / 'model.onnx', 512), digest(bge / 'vocab.txt')
    space = f'{model}/{vocab}/cls/true/256'
    revision = sha(f'title-genres-v1/mean-positive-v2/{space}/local48/{dataset}/{cutoff}'.encode())
    return dict(model=model, vocabulary=vocab, dimensions=768, pooling='cls', lowercase=True,
                maxLength=256, version=revision)


def loads(root, member, dataset, files, version):
    manifest = json.loads((root / 'manifest.json').read_bytes())
    probe = json.loads((root / 'probe.json').read_bytes())
    require(manifest['scope'] == probe['scope'] == 'local48' and dataset == manifest['datasetId'] == probe['dataset']
            and manifest['vectorVersion'] == version and manifest['featureVersion'] == 'dense-v5', '模型范围')
    require(probe['release'] == member['release'] and probe['featureDigest'] == sha(member['manifest'].encode())
            and probe['manifest'] == digest(root / 'manifest.json') and probe['artifact'] == files['model.onnx']
            and probe['user'] == 1 and [e['item'] for e in probe['expected']] == list(range(1, 6)), '探针混代')
    require(json.loads((root / 'model/feature_order.json').read_bytes()) == ORDER, '五列顺序')
    artifacts = [dict(path='model/' + name, sha256=files[name]) for name in ('feature_order.json', 'model.onnx')]
    require(manifest['host'] == 'rec-engine' and manifest['strategies'] ==
            [dict(code='onnx', required=True, files=artifacts, probeRef='independent-csv')]
            and probe['probeRef'] == 'independent-csv', '排序成员')
    for name in ['model.onnx', 'feature_order.json']:
        require(digest(root / 'model' / name) == files[name], '模型摘要')
    return dict(release=member['release'], files=artifacts, manifest=probe['manifest'], probe=digest(root / 'probe.json'), expected=probe['expected'])


def freeze(root, project, pins, source_pin, behavior, behavior_pin, bge):
    require(digest(pins) == source_pin, '外部来源指纹')
    files = {}
    for line in pins.read_text().splitlines():
        expected, name = line.split()
        path = project / name
        require(not Path(name).is_absolute() and '..' not in Path(name).parts and digest(path) == expected
                and path.name not in files, '来源文件')
        files[path.name] = expected
    data = project / 'recsys-offline/data/ml-latest-small'
    categories = {int(r['movieId']): ('Unknown' if r['genres'] in ('', '(no genres listed)') else
                  r['genres'].split('|')[0].strip()) for r in rows(data / 'movies.csv')}
    events = [(int(r['timestamp']), int(r['userId']), int(r['movieId']), float(r['rating']))
              for r in rows(data / 'ratings.csv')]
    cutoff = max(r[0] for r in events)
    dataset = sha(f'movielens-small-v1/{cutoff}'.encode() + bytes.fromhex(files['movies.csv'] + files['ratings.csv']))
    reference = aggregate([r[1:] for r in events], categories, 1, range(1, 6))
    members = json.loads((root / 'generations.json').read_bytes())
    generations(members, reference, dataset, cutoff, time.time())
    recall = root / 'recall/manifest.json'
    bundle = json.loads(recall.read_bytes())
    require(bundle['datasetId'] == dataset and bundle['scope'] == 'local48' and bundle['host'] == 'rec-engine'
            and set(bundle['files']) == {'user_tower.onnx', 'tower_schema.json', 'mind_user.onnx',
            'mind_schema.json', 'mind_item_vocab.csv', 'lightgcn_schema.json', 'tiger.onnx', 'tiger_schema.json',
            'item_tower.csv', 'mind_item_embedding.csv', 'graph_user_embedding.csv', 'graph_item_embedding.csv',
            'item_semantic_id.csv'}, '召回包范围')
    for name, pin in bundle['files'].items():
        require(pin == files[name] == digest(root / 'recall' / name), '召回成员')
    space = vector_space(bge, dataset, cutoff)
    models = [loads(root / name, member, dataset, files, space['version'])
              for name, member in zip(['previous', 'current'], members, strict=True)]
    require(models[0]['expected'] == models[1]['expected'], '两代同源得分不一致')
    # 只在包外来源指纹、模型摘要和五列契约均通过后运行独立 CPU 推理。
    import numpy as np
    import onnxruntime as ort
    matrix = np.array([r['values'] for r in reference['candidates']], dtype=np.float32)
    model = (root / 'current/model/model.onnx').read_bytes()
    require(sha(model) == files['model.onnx'], '模型被替换')
    session = ort.InferenceSession(model, providers=['CPUExecutionProvider'])
    scores = session.run(['probabilities'], {'input': matrix})[0][:, 1]
    require(np.isfinite(scores).all() and np.ptp(scores) > 2e-5 and
            np.allclose(scores, [r['score'] for r in models[0]['expected']], rtol=0, atol=1e-5), '参考分')
    training = sample_check(root, events, categories)
    observed = business(behavior, behavior_pin)
    parallel = root / 'parallel'
    event_end = int(datetime.fromisoformat(observed['snapshot']['cutoff'].replace('Z', '+00:00')).timestamp())
    source = sha(f"parallel-v1/{behavior_pin}/{observed['files']['item.csv']}/{event_end}".encode())
    raw = json.loads((parallel / 'generation.json').read_bytes())
    generations([raw], observed['featureReference'], source, event_end, time.time(), 'parallel')
    observed.update(dataset=source, generation=raw, redis=digest(parallel / 'dump.rdb'),
                    feedback=dict(version='v2', eventKey='id', seen='action!=IMPRESSION',
                                  interest=dict(IMPRESSION=0, PLAY=0, LIKE=2, CLICK=1, RATING='value if 4..5 else 0'),
                                  ratingTraining='all RATING events, no exposure or click labels'))
    training.update(seed=42, negatives=2, history='strictly-before-event-second', label='rating>=4',
                    scale='log1p(2147483647)', ratings=files['ratings.csv'], movies=files['movies.csv'])
    until = min(item['expires'] for item in [raw, *members]) - MANIFEST_LIFE + AGE_LIMIT - TTL
    return dict(schema=1, status='REHEARSAL_ONLY', business=observed, sourcePin=source_pin, checkBefore=until,
                dataset=dataset, cutoff=cutoff, policy='v2-rating-only-4-to-5', revisions=0, deletions=0,
                columns=ORDER, defaults=[0, .7, 0, .7, 'user_avg_rating/5'], scope='local48',
                training=training, reference=reference, generations=members, redis=digest(root / 'dump.rdb'),
                recall=dict(manifest=digest(recall), files=bundle['files'], latentDimensions=64,
                            tigerLevels=3, contentVectors=space, derived=digest(root / 'derived.dump', 512)), rank=models)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ('root', 'project', 'pins', 'behavior'):
        parser.add_argument('--' + name, type=Path, required=True)
    parser.add_argument('--bge', type=Path, default=Path.home() / '.recsys/models/bge-base-en-v1.5')
    parser.add_argument('--source-pin', required=True)
    parser.add_argument('--behavior-pin', required=True)
    parser.add_argument('--s2', type=Path, help='独立封存的来源、时间、行数、摘要与水位 JSON')
    parser.add_argument('--verify', help='交接方提供的清单 SHA-256。省略时仅允许新建。')
    args = parser.parse_args()
    receipt = args.root / 'inputs.json'
    payload = encode(freeze(args.root, args.project, args.pins, args.source_pin, args.behavior, args.behavior_pin, args.bge))
    if args.s2 is not None:
        require(encode(json.loads(args.s2.read_bytes())) == encode(json.loads(payload)['business']['snapshot']),
                's2 快照变更，作废关联特征、向量、模型、缓存和验收结果后重建')
    if args.verify is None:
        with receipt.open('xb') as out:
            out.write(payload)
        receipt.chmod(0o444)
    else:
        require(sha(payload) == args.verify == digest(receipt), '清单或输入漂移')
    print('REHEARSAL_ONLY', sha(payload))
