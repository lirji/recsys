#!/usr/bin/env python3
"""为五目标隔离演练造独立的可见回执、动作和播放观测，走实际离线入口及训练器。"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import random
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]
ORDER = ['item_pop_norm', 'item_avg_rating', 'user_act_norm', 'user_avg_rating', 'user_cat_affinity']


def save(path, payload):
    raw = json.dumps(payload, sort_keys=True, allow_nan=False, separators=(',', ':')).encode()
    with path.open('xb') as out:
        out.write(raw)
    return hashlib.sha256(raw).hexdigest()


def fixture(directory, v2=False):
    rng = random.Random(20270101 if v2 else 327)
    start, n, width = 1_600_000_000_000, 2400, 100_000
    end = start + n * width
    dataset = hashlib.sha256(b"objective-synthetic-20270101-v2" if v2 else b"objective-synthetic-327-v1").hexdigest()
    plan = dict(scope='objective-pilot', source='SANDBOX', scene='feed', version='pilot-v1', build='v1',
                modelSha='a' * 64, start=start, end=end, preDays=1, horizon=60000, watermark=end + width,
                holesClosed=True, sourceAccepted=n, minUsers=10, alpha=.05, power=.8, mde=.1,
                maxFallback=.2, maxContamination=0)
    observations = dict(schemaVersion=1, dataset=dataset, approvalRef='local-synthetic', policy='measure-v1',
                        plan=plan, visible=[], actions=[], order=ORDER, contexts=[])
    targets = dict(schema=1, dataset=dataset, scope=plan['scope'], features='objective-pilot:15252d5a-98c3-4484-b221-382f1df4f83f',
                   source=plan['source'], approval='local-synthetic', trainUntil=start+1200*width,
                   calibrateUntil=start+1800*width, watermark=end+9*86_400_000, holesClosed=True,
                   labels=[], retention=[])
    if v2:
        targets.update(schema=2, fitUntil=start+1500*width)
    for i in range(n):
        user, item, exposure = f'u{i//4}', f'movie{i}', f'e{i:05d}'
        at = start+i*width
        arm = 'v1' if i//4 % 2 == 0 else 'onnx'
        meta = dict(scope=plan['scope'], scene=plan['scene'], policy=observations['policy'])
        common = dict(user=user, item=item, traffic=plan['source'], arm=arm)
        fact = dict(**common, id=exposure, at=at, accepted=True, version=plan['version'],
                    requested=arm, served='rule' if arm == 'v1' else arm, reason='ok',
                    artifact='v1' if arm == 'v1' else plan['modelSha'])
        observations['visible'].append(dict(**meta, issued=at-1, expires=at+width, qualified=True, fact=fact))
        dense = [rng.random() for _ in ORDER]
        if i//4 % 5 == 0:
            dense[2] = 0
        observations['contexts'].append(dict(exposure=exposure, available=at-5, dense=dense))
        clicked = rng.random() < .12 + .55*dense[4] + .22*dense[0]
        if clicked:
            click = dict(**common, id=f'click{i}', exposure=exposure, at=at+30, verified=True)
            observations['actions'].append(dict(**meta, version=plan['version'], action='CLICK', fact=click))
        duration = (15000, 180000, 900000)[i % 3]
        plays = []
        if clicked and i % 29 and rng.random() < .35+.55*dense[1]:
            ratio = 1.0 if rng.random() < .1+.55*dense[3] else .12+.7*dense[4]
            p = dict(event=f'p{i}', at=at+31000, fromMs=0, toMs=int(ratio*duration))
            plays = [p, p] if i % 7 == 0 else [p]
        favorite = clicked and i % 13 and rng.random() < .05+.55*dense[4]
        targets['labels'].append(dict(exposure=exposure, user=user, item=item, playMeasured=bool(i % 29),
                                      durationMs=duration if i % 17 else None, plays=plays,
                                      favoriteMeasured=bool(i % 13), favoriteAt=at+500 if favorite else None))
        if not i % 4:
            targets['retention'].append(dict(user=user, origin=at, measured=True,
                                             returnedAt=at+7*86_400_000 if rng.random() < .35 else None))
    targets['observations'] = save(directory/'observations.json', observations)
    return targets['observations'], save(directory/'targets.json', targets), targets['watermark']//1000


def verify_rows(directory, data):
    """按合成输入的可见时间与采集开关逐行复核掩码，不依赖导出行序。"""
    source = json.loads((directory/'observations.json').read_bytes())
    targets = json.loads((directory/'targets.json').read_bytes())
    clicked = {r['fact']['exposure'] for r in source['actions'] if r['action'] == 'CLICK'}
    times = {v['fact']['id']: v['fact']['at'] for v in source['visible']}
    labels = {v['exposure']: v for v in targets['labels']}
    actual = {tuple(r['dense']): r for r in data['rows']}
    for context in source['contexts']:
        key = context['exposure']
        t, label = times[key], labels[key]
        split = ('train' if t < targets['trainUntil'] else 'test' if t >= targets['calibrateUntil']
                 else 'calibrate' if targets['schema'] == 1 else 'calibration_fit' if t < targets['fitUntil']
                 else 'calibration_select')
        play = int(bool(label['plays'])) if key in clicked and label['playMeasured'] else None
        favorite = int(label['favoriteAt'] is not None) if key in clicked and label['favoriteMeasured'] else None
        # 该夹具的片段均从零开始，重投只计一次。
        watched = max(p['toMs'] for p in label['plays'])/label['durationMs'] if play and label['durationMs'] else None
        expected = [split, int(key in clicked), play, watched, int(watched == 1) if watched else None, favorite]
        row = actual.pop(tuple(context['dense']))
        if [row[k] for k in ('split', 'click', 'play', 'watched', 'completed', 'favorite')] != expected:
            raise ValueError('窗口或条件标签不一致')
    if actual:
        raise ValueError('额外样本')


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--jar', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--samples-only', action='store_true')
    parser.add_argument('--v2', action='store_true')
    args = parser.parse_args()
    out = args.output.absolute()
    out.mkdir(mode=0o700)
    pin, side, cutoff = fixture(out, args.v2)
    samples = out/'samples.json'
    java_env = {k: os.environ[k] for k in ('PATH', 'JAVA_HOME', 'LANG', 'TMPDIR') if k in os.environ}
    subprocess.run(['java', '-Duser.home='+str(out), '-jar', str(args.jar.resolve(strict=True)),
                    '--job=objective-samples', '--observations='+str(out/'observations.json'),
                    '--observations-sha256='+pin, '--targets='+str(out/'targets.json'),
                    '--targets-sha256='+side, '--cutoff='+str(cutoff), '--output='+str(samples),
                    '--spring.cloud.nacos.config.enabled=false', '--spring.cloud.nacos.discovery.enabled=false',
                    '--spring.cloud.nacos.config.import-check.enabled=false'], check=True, cwd=out, env=java_env)
    data = json.loads(samples.read_bytes())
    if len(data['rows']) != 2400 or data['embargoed'] or data['retentionUsers'] != 600:
        raise ValueError('invalid sample partition or attribution')
    verify_rows(out, data)
    digest = hashlib.sha256(samples.read_bytes()).hexdigest()
    print('OBJECTIVE samples', digest, flush=True)
    if not args.samples_only:
        subprocess.run([sys.executable, '-B', str(ROOT/'recsys-offline/train/train_objectives.py'),
                        '--samples', str(samples), '--sha256', digest, '--output', str(out/'bundle')], check=True)


if __name__ == '__main__':
    main()
