"""独立复算 labs 的合成广告输入和按用户计算的估计量。无网络或账务写入。"""
import argparse
import csv
from datetime import datetime, timedelta
import hashlib
import json
import math
from pathlib import Path
import random
from statistics import NormalDist
import sys

from batch2_cvr import audit


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def cvr(root):
    """按 FrozenAdCvrPostgresTest.largeParity 重建带有效和可见时点的完整快照。"""
    sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'recsys-offline/train'))
    import train_dfm as dfm

    audit(root)
    m = json.loads((root / 'manifest.json').read_bytes())
    require(m['mode'] == 'SYNTHETIC' and m['approvalRef'] == 'lab' and m['schemaVersion'] == 1
            and m['featureOrder'] == dfm.DENSE_COLS, '数据模式或特征顺序')
    base = datetime(2026, 1, 1)

    def stamp(seconds):
        return (base + timedelta(seconds=seconds)).isoformat() + 'Z'

    w = dict(source='ad_event', sourceId='fixture', snapshotId='v1', zone='+08:00', start=stamp(0),
             split=stamp(864000), cutoff=stamp(1728000), watermark=stamp(1728000), horizonSeconds=86400, gaps=[])
    require(m['window'] == w, '成熟窗口或水位')
    events = []
    with (root / 'samples.csv').open() as f:
        rows = list(csv.DictReader(f))
    for i, row in enumerate(rows, 1):
        train = i <= 8000
        at = 60*i if train else 864000 + 60*(i-8000)
        require(at + w['horizonSeconds'] <= (864000 if train else 1728000), '未成熟')
        dense = [i % k / (k-1) for k in (101, 13, 19, 23, 17)]
        require([float(row[k]) for k in dfm.DENSE_COLS] == dense, f'特征值 {i}')
        feature = dict(version='v1', effectiveAt=w['start'], availableAt=stamp(at),
                       itemId=1+i%251, category=row['category'], dense=dense)
        for offset in range(1 + int(row['converted'])):
            time = stamp(at + offset * (1+i%3600))
            events.append(dict(id=2*i+offset, kind='CONVERSION' if offset else 'CLICK', requestId=f'op{i}',
                               userId=i, adId=9, at=time, visibleAt=time, feature=None if offset else feature))
    events.sort(key=lambda e: (e['at'], e['id']))
    snapshot = dict(schemaVersion=1, mode='SYNTHETIC', approvalRef='lab', window=w,
                    featureOrder=dfm.DENSE_COLS, events=events)
    pin = hashlib.sha256(json.dumps(snapshot, separators=(',', ':')).encode()).hexdigest()
    require(len(events) == m['sourceRows'] == 15000 and pin == m['snapshotSha256'], '快照时点或血缘')
    require(m['samplesSha256'] == digest(root / 'samples.csv')
            and m['lineageSha256'] == digest(root / 'lineage.jsonl'), '样本摘要')
    counts = {}
    for part in ('train', 'valid'):
        subset = [r for r in rows if r['split'] == part]
        hits = sum(int(r['converted']) for r in subset)
        for key in ('Rows', 'Covered', 'Clicks'):
            counts[part + key] = len(subset)
        counts[part + 'Positive'] = hits
        counts[part + 'Negative'] = len(subset)-hits
        counts[part + 'Censored'] = 0
    require(counts == m['quality'], '切分或正负样本数')
    vocab = dfm.build_vocab([r['category'] for r in rows[:8000]])
    probe = dfm.pd.DataFrame({'user_id': [1]*5, 'item_id': [2]*5,
                              'category': ['group1', 'only-valid', None, '', float('nan')]})
    require(vocab == {'group0': 1, 'group1': 2, 'group2': 3} and
            dfm.encode_sparse(probe, vocab)[:, 2].tolist() == [2, 0, 0, 0, 0], '词表泄漏或缺失回退')
    return dict(snapshot=pin, quality=counts, vocab=vocab, unknownCode=0)


def unique(rows):
    result = {}
    for row in rows:
        key = row['id'] if 'id' in row else row['fact']['id']
        require(result.setdefault(key, row) == row, '同号异文')
    return result


def experiment(root):
    """按分配用户去重，保留回退，独立复算原始差和双侧正态区间。"""
    trial = json.loads((root / 'trial.json').read_bytes())
    report = json.loads((root / 'report.json').read_bytes())
    design = json.loads((root / 'design.json').read_bytes())
    require(report['trial'] == digest(root / 'trial.json') and report['conclusion'] == 'WITHHELD'
            and trial['design'] == report['design'] == digest(root / 'design.json')
            and design['aa']['end'] + design['horizon'] <= design['ab']['start'], '试验封存或顺序')
    results = {}
    for phase, candidate in [('aa', 'placebo'), ('ab', 'onnx')]:
        path = root / (phase + '.json')
        observed = json.loads(path.read_bytes())
        plan = observed['plan']
        seal = trial[phase]
        require(seal['observations'] == digest(path) and plan['source'] == 'SANDBOX'
                and plan['holesClosed'] and plan['watermark'] >= plan['end'] + plan['horizon']
                and plan['horizon'] == design['horizon']
                and all(plan[k] == design[phase][k] for k in ('version', 'start', 'end')), '试验完整性')
        assigned, exposures, fallback = {}, {}, set()
        visible = unique(observed['visible'])
        requests = unique(seal['requests'])
        require(len(requests) == seal['expectedRequests'] == 400, '请求缺失')
        for r in requests.values():
            user, arm = r['user'], r['arm']
            require(user not in assigned and arm in ('v1', candidate) and r['member'] in seal['members']
                    and r['version'] == plan['version'] and r['fixedLayers'] == design['fixedLayers']
                    and r['durationMs'] >= 0, '污染或保护指标')
            assigned[user] = arm
            require(len(r['exposures']) == 1, '曝光覆盖')
            key = r['exposures'][0]
            v = visible[key]
            f = v['fact']
            require(v['qualified'] and f['accepted'] and f['user'] == user and f['arm'] == arm
                    and f['traffic'] == 'SANDBOX' and f['version'] == plan['version']
                    and plan['start'] <= r['at'] <= f['at'] < plan['end']
                    and v['issued'] <= f['at'] < v['expires'], '曝光归属或窗口')
            exposures[key] = f
            if f['reason'] != 'ok':
                fallback.add(user)
        require(set(exposures) == {k for k, v in visible.items() if v['fact']['at'] >= plan['start']}, '多余曝光')
        hits = set()
        for row in unique(observed['actions']).values():
            action = row['fact']
            if action['exposure'] not in exposures:
                require(action['at'] < plan['start'], '未知点击')
                continue
            f = exposures[action['exposure']]
            require(row['action'] == 'CLICK' and action['verified'] and row['version'] == plan['version']
                    and all(action[k] == f[k] for k in ('arm', 'item', 'traffic', 'user'))
                    and f['at'] <= action['at'] < f['at'] + plan['horizon'], '点击血缘或窗口')
            hits.add(action['user'])
        arms = [{u for u, a in assigned.items() if a == label} for label in ('v1', candidate)]
        guardrails = {}
        for label in ('v1', candidate):
            group = [r for r in requests.values() if r['arm'] == label]
            require(len(group) == 200, '分组比例')
            p95 = sorted(r['durationMs'] for r in group)[math.ceil(.95*len(group))-1]
            errors = sum(not r['success'] for r in group)/len(group)
            require(p95 <= design['maxP95Ms'] and errors <= design['maxErrorRate']
                    and p95 == report[phase][label+'_p95_ms']
                    and errors == report[phase][label+'_error_rate'], '保护指标')
            guardrails[label] = dict(p95Ms=p95, errorRate=errors)
        rates = [len(group & hits)/len(group) for group in arms]
        require([len(g) for g in arms] == [200, 200] and rates == [.25, .25 if phase == 'aa' else .5]
                and len(fallback) == report[phase]['fallback'] == int(phase == 'ab'), '用户分母或回退')
        diff = rates[1] - rates[0]
        width = NormalDist().inv_cdf(1-design['alpha']/2) * math.sqrt(sum(p*(1-p)/(len(g)-1) for p, g in zip(rates, arms)))
        interval = [diff-width, diff+width]
        require(all(math.isclose(report[phase]['raw_'+k], v, abs_tol=1e-7)
                    for k, v in zip(('lo', 'hi', 'diff'), [*interval, diff])), '区间不符')
        results[phase] = dict(users=len(assigned), fallback=len(fallback), rates=rates, diff=diff, ci95=interval,
                              guardrails=guardrails)
    return results


def arithmetic(effect=True):
    """精确算术组与真实隔离机会分离，每名用户只占一行。"""
    rows = []
    for score in (500000, -100000):
        for arm in ('CONTROL', 'TREATMENT'):
            treated = arm == 'TREATMENT'
            threshold = (300 if score > 0 else 100) if effect and treated else 150
            for i in range(400):
                rows.append(dict(user=len(rows), arm=arm, validation=True, score=score, opportunities=3,
                                 result=i < threshold, mature=1100, watermark=1200, first=100,
                                 occurred=200 if i < threshold else None, source='independent',
                                 reserved=int(treated), visible=int(treated), charged=int(treated),
                                 released=0, cost=100*int(treated)))
    return rows


def estimate(rows, now, expected, source, p=.5):
    """仅接收逐人去重的结算与结果。缺失、未知、未成熟时保留分母，禁止估计。"""
    require(0 < len(rows) == expected <= 50000 and .05 <= p <= .95 and source, '分母或倾向概率')
    seen, sample = set(), []
    missing = unknown = immature = cost = visible = 0
    for r in rows:
        user, arm = r['user'], r.get('arm')
        require(user is not None and user not in seen, '用户重复或缺失')
        seen.add(user)
        require(type(r['validation']) is bool and r['opportunities'] > 0 and all(
            type(r[k]) is int and r[k] >= 0 for k in ('reserved', 'visible', 'charged', 'released', 'cost'))
            and r['charged'] + r['released'] == r['reserved']
            and r['charged'] <= r['visible'] <= r['reserved'] <= r['opportunities']
            and (r['charged'] or not r['cost']), '未结算')
        if arm != 'TREATMENT':
            require(not r['reserved'], '非投放组活动')
        if arm not in ('TREATMENT', 'CONTROL') or r.get('score') is None:
            require(not r['reserved'], '未知资格活动')
            unknown += 1
            continue
        if r['mature'] > r.get('observedAt', now):
            immature += 1
            missing += int(r.get('result') is None)
            continue
        if r.get('result') is None:
            missing += 1
            continue
        require(type(r['result']) is bool and r['source'] == source and r['first'] < r['mature']
                and r['mature'] <= r['watermark'] <= now and
                (r['first'] <= r['occurred'] < r['mature'] if r['result'] else r['occurred'] is None), '独立结果')
        if r['validation']:
            sample.append((r['score'], arm == 'TREATMENT', r['result']))
            cost += r['cost']
            visible += r['visible']
    report = dict(users=len(rows), missing=missing, unknown=unknown, immature=immature, estimates=None)
    n = len(sample)
    treated = sum(t for _, t, _ in sample)
    if (missing or unknown or immature or not visible or min(treated, n-treated) < 200
            or abs(treated-p*n) > .05*n or len({t for _, t, y in sample if y}) != 2):
        return report
    sample.sort(key=lambda r: -r[0])
    scores = sorted({s for s, _, _ in sample}, reverse=True)
    index = {s: i for i, s in enumerate(scores)}
    subjects = [(index[s], y/p if t else -y/(1-p)) for s, t, y in sample]

    def curve(draw):
        # 同分层内取平均排名，直接对每人贡献加权，不依赖标签排序。
        counts, totals = [0]*len(scores), [0.]*len(scores)
        for group, z in draw:
            counts[group] += 1
            totals[group] += z
        area = 0.
        remaining = n
        for count, total in zip(counts, totals):
            area += total * (remaining-count/2) / n**2
            remaining -= count
        delta = sum(totals)/n
        return delta, area, area-delta/2

    values = curve(subjects)
    rng = random.Random(0x5245535953)
    draws = [curve(rng.choices(subjects, k=n)) for _ in range(400)]
    metrics = {}
    for name, value, distribution in zip(('effect', 'auuc', 'qini'), values, zip(*draws)):
        seq = sorted(distribution)
        metrics[name] = dict(value=value, ci95=[seq[9], seq[389]])
    for positive, label in [(True, 'positiveScore'), (False, 'otherScore')]:
        part = [z for group, z in subjects if (scores[group] > 0) == positive]
        metrics[label] = sum(part)/len(part) if part else None
    expected_cost = cost/p/n
    report.update(validation=n, treatment=treated, control=n-treated, visible=visible, costMicros=cost,
                  estimates=dict(**metrics, expectedCostMicros=expected_cost,
                                 incrementalCostMicros=expected_cost/values[0] if values[0] > 0 else None))
    return report


def trial_users(path):
    """只接受 23 号独占账本的完整逐人快照，不读取或写入真实预算。"""
    units = json.loads(path.read_bytes())
    require(isinstance(units, list) and len(units) == 4000, '试验人数不符')
    operations, rows = set(), []
    for u in units:
        require(u['treatmentBps'] == 5000 and u['pending'] == 0 and u['subject']
                and u['opportunities'] == 3 and isinstance(u['operations'], list)
                and len(u['operations']) == 3 and all(u['operations']), '入组概率、机会数或待结算不符')
        operations.update(u['operations'])
        arm = None
        if type(u.get('treatment')) is bool:
            arm = 'TREATMENT' if u['treatment'] else 'CONTROL'
        score = u.get('scorePpm')
        require(score is None or (type(score) is int and abs(score) <= 1000000), '首次评分')
        require(type(u['nowMs']) is int and 0 < u['firstMs'] < u['matureMs'], '观察窗口')
        if u.get('result') is not None:
            require(u['watermarkMs'] <= u['nowMs'], '未来水位')
        rows.append(dict(user=u['subject'], arm=arm, score=score, validation=u['validation'], observedAt=u['nowMs'],
                         result=u.get('result'), source=u.get('source'), first=u['firstMs'],
                         mature=u['matureMs'], occurred=u.get('occurredMs'), watermark=u.get('watermarkMs'),
                         opportunities=u['opportunities'], reserved=u['reserved'], visible=u['visible'],
                         charged=u['charged'], released=u['released'], cost=u['costMicros']))
    require(len(operations) == 12000, '原机会号重复')
    report = estimate(rows, max(u['nowMs'] for u in units), 4000, 'independent')
    report.update(inputSha256=digest(path), opportunities=len(operations),
                  allCostMicros=sum(r['cost'] for r in rows),
                  controlReserved=sum(r['reserved'] for r in rows if r['arm'] == 'CONTROL'))
    return report


def auction_rounds(actual, predicted):
    baseline = [.2, .3]
    require(len(predicted) == 2 and predicted[0] != predicted[1]
            and all(0 <= x <= 1 for x in predicted) and predicted != baseline, '预测未变化')
    require(actual == [baseline]*100 + [predicted]*100 + [baseline]*100, '关开关竞价入参')
    return [x-y for x, y in zip(predicted, baseline)]


def hosts(root, frozen):
    """只读复验 cases-sync 的 11 号尝试目录。直接用 ONNX 计算两候选参考值。"""
    import numpy as np
    import onnxruntime as ort
    from check_cvr_rollout import verify

    def read(path):
        return json.loads(path.read_bytes())

    model = root/'train/1/bundle'
    manifest = read(model/'manifest.json')
    pin = digest(model/'manifest.json')
    require(manifest['mode'] == 'SYNTHETIC' and manifest['dataset']['samplesSha256'] == digest(frozen/'samples.csv')
            and manifest['dataset']['lineageSha256'] == digest(frozen/'lineage.jsonl'), '模型输入不符')
    for name in ('model_dfm_cvr.onnx', 'dfm_cvr_category_vocab.json', 'dfm_cvr_schema.json'):
        require(manifest['files'][name] == digest(model/name), '模型摘要')
    require(read(model/'dfm_cvr_category_vocab.json') == {'group0': 1, 'group1': 2, 'group2': 3}, '词表')
    options = ort.SessionOptions()
    options.intra_op_num_threads = options.inter_op_num_threads = 1
    runtime = ort.InferenceSession((model/'model_dfm_cvr.onnx').read_bytes(), options,
                                   providers=['CPUExecutionProvider'])
    scores = runtime.run(['pcvr'], {'dense': np.array([[0., .7, 0., .7, .7]]*2, dtype=np.float32),
                                    'sparse': np.array([[42, 1, 0], [42, 2, 0]], dtype=np.int64)})[0]
    require(scores.shape == (2, 1), '预测形状')
    host, reject = root/'hosts/1', root/'reject-online/1'
    require(read(reject/'formal.json') == dict(pin=pin, enabled=True, ready=False, version='none'), '正式拒绝')
    local, remote = [read(host/f'{m}.json') for m in ('in-process', 'grpc')]
    require(local['pid'] != remote['pid'] and local['port'] == 0 and 0 < remote['port'] <= 65535
            and read(host/'engine.json') == dict(pid=local['pid'], server=remote['pid'], port=remote['port']),
            '宿主身份')
    result = dict(bundle=pin)
    for folder, mode in [(host, 'in-process'), (host, 'grpc'), (reject, 'in-process')]:
        identity = read(folder/f'{mode}.json')
        predicted = identity['scores']
        delta = auction_rounds(read(folder/f'{mode}-auction.json'), predicted)
        require(identity['pid'] > 0 and identity['pin'] == pin
                and np.allclose(scores[:, 0], predicted, atol=1e-5, rtol=0), '实际评分')
        previous = ''
        for idx, version in enumerate(('none', pin, 'none')):
            current = (folder/f'{mode}-{idx}.prom').read_text()
            verify(previous, current, mode, version, 'false', 'false', 200)
            previous = current
        result[folder.parent.name+'/'+mode] = dict(predicted=predicted, delta=delta, requests=300)
    return result


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('labs', type=Path)
    parser.add_argument('--item11', type=Path, help='独占实测后传入 11 号证据目录')
    parser.add_argument('--trial-users', type=Path, help='23 号 trial-users.json')
    args = parser.parse_args()
    labs = args.labs
    print(json.dumps(dict(scope='SYNTHETIC_ONLY', conclusion='WITHHELD', cvr=cvr(labs/'cvr'),
                          hosts=hosts(args.item11, labs/'cvr') if args.item11 else None,
                          trial=trial_users(args.trial_users) if args.trial_users else None,
                          experiment=experiment(labs/'experiment'),
                          arithmetic=estimate(arithmetic(), 1200, 1600, 'independent'),
                          zero=estimate(arithmetic(False), 1200, 1600, 'independent'),
                          requiresEvidence={'10': 'two-source export', '11': 'hosts, rejection and rollback',
                                            '12': 'sealed replay', '18': 'isolated settlement',
                                            '23': '4000 assignments and independent outcomes'}),
                     sort_keys=True, allow_nan=False))
