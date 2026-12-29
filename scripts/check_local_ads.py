"""只读核验旧广告样本与本地模型的数值兼容性。无训练、分组、发布与计费能力。"""
import argparse
import hashlib
import io
import json
from pathlib import Path

import numpy as np
import onnxruntime as ort
import pandas as pd


def require(value, reason):
    if not value:
        raise ValueError(reason)


def inspect(project, uplift):
    train = project / 'recsys-offline/train'
    model = project / 'recsys-ad/src/main/resources/model'
    prefix = 'uplift' if uplift else 'dfm_cvr'
    csv = (train / ('ad_uplift_samples.csv' if uplift else 'ad_cvr_samples.csv')).read_bytes()
    df = pd.read_csv(io.BytesIO(csv), keep_default_na=False)
    schema = json.loads((model / (prefix + '_schema.json')).read_bytes())
    raw = (model / ('model_' + prefix + '.onnx')).read_bytes()
    target = 'outcome' if uplift else 'converted'
    require(df.split.isin(['train', 'valid']).all() and df[target].isin([0, 1]).all(), '标签或分区错误')
    require(all(set(df.loc[df.split == part, target]) == {0, 1} for part in ('train', 'valid')), '缺标签类别')
    keys = ['user_id', 'item_id']
    if uplift:
        keys += ['ad_id', 'advertiser_id']
        require(schema['algorithm'] == 'tarnet_ipw' and schema['sparse_order'] == keys
                and schema['dense_order'] == ['pctr', 'pcvr', 'quality', 'relevance', 'log_bid'], 'Uplift 契约错误')
        require(df.groupby('user_id').split.nunique().max() == 1, '训练与验证用户重叠')
        require(df.treatment.isin([0, 1]).all() and df.propensity.between(.01, .99, inclusive='neither').all(),
                '分组或倾向概率错误')
        require(len(df[df.outcome == 1].groupby(['split', 'treatment'])) == 4, '缺少分组或正样本')
        df['log_bid'] = np.log1p(np.maximum(df.bid, 0))
    else:
        require(schema['model'] == prefix and schema['sparse_order'] == keys + ['category']
                and schema['dense_order'] == ['item_pop_norm', 'item_avg_rating', 'user_act_norm',
                                              'user_avg_rating', 'user_cat_affinity'], 'DFM 契约错误')
    sparse = []
    for key in keys:
        buckets = schema[key[:-3] + '_buckets']
        require(pd.api.types.is_integer_dtype(df[key]) and (df[key] > 0).all() and buckets > 0, '稀疏输入错误')
        sparse.append(df[key].to_numpy() % buckets)
    if not uplift:
        vocab = json.loads((model / 'dfm_cvr_category_vocab.json').read_bytes())
        require(sorted(vocab.values()) == list(range(1, schema['sparse_cardinalities'][2])), '类目词表错误')
        sparse.append(df.category.map(vocab).fillna(0).to_numpy())
    dense = df[schema['dense_order']].to_numpy(dtype=np.float32)
    require(np.isfinite(dense).all(), '存在非有限特征')
    session = ort.InferenceSession(raw, providers=['CPUExecutionProvider'])
    outputs = session.run(['mu0', 'mu1'] if uplift else ['pcvr'],
                          {'dense': dense, 'sparse': np.stack(sparse, axis=1).astype(np.int64)})
    for scores in outputs:
        require(scores.shape == (len(df), 1) and np.isfinite(scores).all()
                and scores.min() >= 0 and scores.max() <= 1 and np.ptp(scores) > 0, '无有效预测')
    return {'model': prefix, 'train': int((df.split == 'train').sum()), 'validation': int((df.split == 'valid').sum()),
            'outputs': len(outputs), 'sampleSha256': hashlib.sha256(csv).hexdigest(),
            'modelSha256': hashlib.sha256(raw).hexdigest(), 'status': 'LOCAL_INFERENCE_ONLY'}


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--project', type=Path, default=Path(__file__).resolve().parents[1])
    root = parser.parse_args().project.resolve()
    for mode in (False, True):
        print(json.dumps(inspect(root, mode)))
