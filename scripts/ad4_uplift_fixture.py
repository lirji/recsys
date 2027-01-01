"""仅为隔离试点生成合成 TARNet/IPW 测试输入，不写宿主资源或发布目录。"""
import argparse
import csv
import hashlib
import json
import os
from pathlib import Path
import random
import sys
from unittest.mock import patch


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def build(output):
    output.mkdir(mode=0o700, parents=True, exist_ok=False)
    for key in ('OPENBLAS_NUM_THREADS', 'MKL_NUM_THREADS', 'OMP_NUM_THREADS', 'VECLIB_MAXIMUM_THREADS'):
        os.environ[key] = '1'
    import numpy as np
    import onnxruntime as ort
    import torch
    sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'recsys-offline/train'))
    import train_uplift as trainer

    torch.set_num_threads(1)
    sample = output / 'synthetic.csv'
    rng = random.Random(20270101)
    with sample.open('x', newline='') as f:
        writer = csv.writer(f)
        writer.writerow('user_id item_id ad_id advertiser_id pctr pcvr quality relevance bid '
                        'treatment propensity outcome split'.split())
        # 潜在结果由独立噪声和特征决定，不使用待评估 4000 人、曝光或费用。
        for i in range(2048):
            quality, noise = rng.random(), rng.random()
            treated = rng.randrange(2)
            y = int(noise < .12 + .08 * quality + treated * (.18 + .25 * quality))
            writer.writerow([9000000+i, 1+i%101, 1+i%37, 1+i%5, .03, .1, quality,
                             rng.random(), 10+i%50, treated, .5, y, 'train' if i < 1536 else 'valid'])
    options = ort.SessionOptions()
    options.intra_op_num_threads = options.inter_op_num_threads = 1
    version = 'synthetic-ad4-v1'
    # 旧训练器默认路径在宿主内，此处只替换输出目录和回读线程数。
    session = ort.InferenceSession
    args = argparse.Namespace(samples=sample, model_version=version, epochs=8)
    with patch.object(trainer, 'MODEL_DIR', str(output)), patch.object(trainer, 'cli', return_value=args), \
            patch.object(ort, 'InferenceSession', side_effect=lambda *a, **kw: session(*a, sess_options=options, **kw)):
        trainer.main()

    model = output / 'model_uplift.onnx'
    schema = output / 'uplift_schema.json'
    meta = json.loads(schema.read_bytes())
    if meta['algorithm'] != 'tarnet_ipw' or meta['model_version'] != version:
        raise ValueError('合成模型契约不匹配')
    runtime = session(str(model), sess_options=options, providers=['CPUExecutionProvider'])
    probes = {'dense': np.array([[.03, .1, .5, .4, np.log1p(15)]]*3, dtype=np.float32),
              'sparse': np.array([[i, 1, 2, 3] for i in range(1, 4)], dtype=np.int64)}
    heads = runtime.run(['mu0', 'mu1'], probes)
    if any(h.shape != (3, 1) or not np.all((0 <= h) & (h <= 1)) or np.ptp(h) == 0 for h in heads):
        raise ValueError('双头回读失败')
    receipt = {'scope': 'SYNTHETIC_TEST_ONLY', 'publish': False, 'trainerSha256': sha(Path(trainer.__file__)),
               'sha256': {p.name: sha(p) for p in (model, schema, sample)},
               'inputs': {k: v.tolist() for k, v in probes.items()},
               'outputs': dict(zip(('mu0', 'mu1'), (h.tolist() for h in heads)))}
    (output / 'probe.json').write_text(json.dumps(receipt, indent=2) + '\n')


if __name__ == '__main__':
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path, required=True)
    build(parser.parse_args().output.resolve())
