"""隔离验证双塔、MIND、LightGCN、TIGER 的模型与索引输入。不会写入派生库。"""
import argparse
import csv
import hashlib
import json
import re
import shutil
import tempfile
from pathlib import Path

import numpy as np
import onnxruntime as ort


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def read_csv(path, header=None):
    with path.open(encoding='utf8', newline='') as stream:
        reader = csv.reader(stream)
        if header is not None:
            require(next(reader) == header, f'{path.name} 表头')
        yield from reader


def vectors(path, eligible, schema=None, key='id'):
    header = None if schema is None else ['model_version', key] + [f'v{i}' for i in range(64)]
    result = {}
    for row in read_csv(path, header):
        if schema is not None:
            require(row[0] == schema['model_version'], f'{path.name} 版本')
            row = row[1:]
        idx = int(row[0])
        require(idx in eligible and idx not in result, f'{path.name} 孤儿或重复')
        vector = np.asarray(row[1:], dtype=np.float32)
        require(vector.shape == (64,) and np.isfinite(vector).all()
                and 0 < np.linalg.norm(vector) < np.inf, f'{path.name} 向量无效')
        result[idx] = vector
    require(len(result) > 1, f'{path.name} 空索引')
    return result


def infer(path, name, values, output, shape):
    session = ort.InferenceSession(path.read_bytes(), providers=['CPUExecutionProvider'])
    tensor, = session.run([output], {name: np.asarray([values], dtype=np.int64)})
    require(tensor.shape == (1, *shape) and np.isfinite(tensor).all(), f'{path.name} 输出')
    return tensor[0]


def nearest(index, query):
    # 与 pgvector <=> 的余弦距离一致，兼容导出到 CSV 时的舍入偏差。
    matrix = np.stack(list(index.values())).astype(np.float64)
    scores = matrix @ query / (np.linalg.norm(matrix, axis=1) * np.linalg.norm(query))
    require(np.isfinite(scores).all() and np.ptp(scores) > 0, '无区分度')
    return list(index)[scores.argmax()]


def verify(root):
    model = root / 'recsys-recall/src/main/resources/model'
    train = root / 'recsys-offline/train'
    data = root / 'recsys-offline/data/ml-latest-small'
    movies = {int(r[0]) for r in read_csv(data / 'movies.csv', ['movieId', 'title', 'genres'])}
    users = {int(r[0]) for r in read_csv(data / 'ratings.csv', ['userId', 'movieId', 'rating', 'timestamp'])}

    def schema(name):
        return json.loads((model / (name + '_schema.json')).read_text(encoding='utf8'))

    tower = schema('tower')
    require(tower['dim'] == 64 and tower['user_buckets'] > 0, '双塔维度')
    index = vectors(train / 'item_tower.csv', movies)
    query = infer(model / 'user_tower.onnx', tower['input_name'], [1 % tower['user_buckets']], 'user_vec', (64,))
    print('TWO_TOWER', len(index), '/', len(movies), '最近物品', nearest(index, query))

    graph = schema('lightgcn')
    require(graph['dim'] == 64 and graph['algorithm'] == 'lightgcn', '图契约')
    items = vectors(train / 'graph_item_embedding.csv', movies, graph)
    profiles = vectors(train / 'graph_user_embedding.csv', users, graph)
    require(len(items) == graph['items'] and len(profiles) == graph['users'], '图计数')
    print('GRAPH', len(items), '/', len(movies), len(profiles), '/', len(users),
          '最近物品', nearest(items, profiles[min(profiles)]))

    mind = schema('mind')
    require(mind['dim'] == 64 and mind['pad_index'] == 0 and mind['algorithm'] == 'mind', '多兴趣契约')
    items = vectors(train / 'mind_item_embedding.csv', movies, mind, 'item_id')
    vocab = {}
    for idx, token in read_csv(model / 'mind_item_vocab.csv', ['item_id', 'item_idx']):
        require(int(idx) not in vocab, '重复词表')
        vocab[int(idx)] = int(token)
    require(vocab.keys() == items.keys() and sorted(vocab.values()) == list(range(1, len(items) + 1)), '词表错配')
    history = [0] * (mind['max_history'] - 2) + [1, len(vocab)]
    interests = infer(model / 'mind_user.onnx', mind['input_name'], history, mind['output_name'],
                      (mind['num_interests'], 64))
    print('MIND', len(items), '/', len(movies), '各兴趣最近物品', [nearest(items, v) for v in interests])

    tiger = schema('tiger')
    size, base = tiger['codes'], tiger['code_token_base']
    require(tiger['levels'] == 3 and tiger['vocab'] == base + 3 * size
            and 0 <= tiger['pad'] < tiger['bos'] < base and tiger['max_hist'] * 3 + 4 <= tiger['max_len'], '码本契约')
    codes = {}
    for idx, *row in read_csv(train / 'item_semantic_id.csv', ['item_id', 'c0', 'c1', 'c2']):
        require(int(idx) in movies and int(idx) not in codes and len(row) == 3
                and all(0 <= int(c) < size for c in row), '语义码无效')
        codes[int(idx)] = tuple(map(int, row))
    require(len(codes) > 1, '无语义码')
    tokens = [base + level * size + c for level, c in enumerate(codes[min(codes)])] + [tiger['bos']]
    generated = []
    for level in range(3):
        logits = infer(model / 'tiger.onnx', 'tokens', tokens, 'logits', (len(tokens), tiger['vocab']))
        start = base + level * size
        code = int(logits[-1, start:start + size].argmax())
        generated.append(code)
        tokens.append(start + code)
    print('TIGER', len(codes), '/', len(movies), '生成前缀命中数',
          [sum(c[:n] == tuple(generated[:n]) for c in codes.values()) for n in (1, 2, 3)])
    files = [*model.glob('*.onnx'), *model.glob('*_schema.json'), model / 'mind_item_vocab.csv',
             *(train / name for name in ('item_tower.csv', 'graph_item_embedding.csv', 'graph_user_embedding.csv',
                                         'mind_item_embedding.csv', 'item_semantic_id.csv'))]
    print('本地文件组摘要', hashlib.sha256(b''.join(hashlib.sha256(p.read_bytes()).digest()
                                              for p in sorted(files))).hexdigest())


def export(root, output, scope):
    """仅从本地只读输入生成新包。独立校验冻结副本，避免边验边改。"""
    require(re.fullmatch(r'[a-zA-Z0-9_-]{1,48}', scope), '范围无效')
    require(not output.exists() and not output.is_symlink(), '输出目录必须是全新路径')
    models = Path('recsys-recall/src/main/resources/model')
    train = Path('recsys-offline/train')
    data = Path('recsys-offline/data/ml-latest-small')
    with tempfile.TemporaryDirectory(prefix='recall-check-', dir=output.parent) as temp:
        frozen = Path(temp)
        bundle = frozen / 'bundle'
        bundle.mkdir(mode=0o700)
        files = {}
        for directory, names in [
            (models, ('user_tower.onnx', 'tower_schema.json', 'mind_user.onnx', 'mind_schema.json',
                      'mind_item_vocab.csv', 'lightgcn_schema.json', 'tiger.onnx', 'tiger_schema.json')),
            (train, ('item_tower.csv', 'mind_item_embedding.csv', 'graph_user_embedding.csv',
                     'graph_item_embedding.csv', 'item_semantic_id.csv')),
            (data, ('movies.csv', 'ratings.csv')),
        ]:
            (frozen / directory).mkdir(parents=True)
            for name in names:
                source = root / directory / name
                require(not source.is_symlink() and source.is_file() and 0 < source.stat().st_size <= 64 << 20,
                        '文件类型或大小不符合要求')
                target = frozen / directory / name
                shutil.copyfile(source, target)
                if directory != data:
                    files[name] = hashlib.sha256(target.read_bytes()).hexdigest()
        verify(frozen)
        cutoff = max(int(r[3]) for r in read_csv(frozen / data / 'ratings.csv',
                                                  ['userId', 'movieId', 'rating', 'timestamp']))
        digest = hashlib.sha256(f'movielens-small-v1/{cutoff}'.encode())
        for name in ('movies.csv', 'ratings.csv'):
            digest.update(hashlib.sha256((frozen / data / name).read_bytes()).digest())
        for directory in (models, train):
            for path in (frozen / directory).iterdir():
                path.rename(bundle / path.name)
        manifest = json.dumps(dict(schemaVersion=1, scope=scope, host='rec-engine',
                                   datasetId=digest.hexdigest(), files=files),
                              sort_keys=True, separators=(',', ':')).encode()
        (bundle / 'manifest.json').write_bytes(manifest)
        require(not output.exists() and not output.is_symlink(), '输出路径已被占用')
        bundle.rename(output)
        print('隔离目录', scope, '数据集', digest.hexdigest(), '清单摘要', hashlib.sha256(manifest).hexdigest())


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--project', type=Path, default=Path(__file__).resolve().parents[1])
    parser.add_argument('--export', type=Path, help='生成新目录，仅限隔离验收')
    parser.add_argument('--scope', default='local')
    args = parser.parse_args()
    if args.export is None:
        verify(args.project.resolve())
    else:
        export(args.project.resolve(), args.export.absolute(), args.scope)
