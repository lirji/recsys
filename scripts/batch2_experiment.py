"""12 独立重算 SANDBOX 黄金批的请求、用户聚类方差和 A/A、A/B 区间。"""
from collections import defaultdict
import hashlib
import json
import math
from pathlib import Path
from statistics import NormalDist
import sys


def require(value, message):
    if not value:
        raise ValueError(message)


def distinct(rows, key):
    result = {}
    for row in rows:
        require(result.setdefault(key(row), row) == row, '同号异文')
    return list(result.values())


def arm_stats(users):
    count = len(users)
    total = sum(n for n, _ in users)
    require(count > 1 and total > 0, '无有效分母')
    ctr = sum(y for _, y in users) / total
    variance = sum((y - ctr*n)**2 for n, y in users) * count / (count-1) / (total**2)
    return ctr, variance


def stage(snapshot, execution, design, key):
    plan = snapshot['plan']
    period = design[key]
    start, end = period['start'], period['end']
    require(plan['source'] == design['source'] == 'SANDBOX' and plan['holesClosed']
            and plan['watermark'] >= end + design['horizon'], '来源或成熟窗错误')
    require(execution['deployment'] == period['deployment'] and execution['effectiveFrom'] <= start
            and end <= execution['effectiveTo'], '版本未覆盖')
    requests = distinct(execution['requests'], lambda r: r['id'])
    require(len(requests) == execution['expectedRequests'] == 400, '请求不完整')
    owners, assigned = {}, {}
    for r in sorted(requests, key=lambda x: (x['at'], x['id'])):
        require(start <= r['at'] < end and r['member'] in execution['members']
                and r['fixedLayers'] == design['fixedLayers'] and r['version'] == period['version'], '实际版本漂移')
        assigned.setdefault(r['user'], r['arm'])
        for ref in r['exposures']:
            require(ref not in owners and r['success'], '曝光归属冲突')
            owners[ref] = r
    rows = distinct(snapshot['visible'], lambda r: r['fact']['id'])
    visible, arms = {}, {}
    for row in sorted(rows, key=lambda r: (r['fact']['at'], r['fact']['id'])):
        v = row['fact']
        if v['at'] < start:
            continue
        owner = owners[v['id']]
        require(row['qualified'] and v['accepted'] and v['traffic'] == 'SANDBOX'
                and v['at'] < end and owner['at'] <= row['issued'] <= v['at'] < row['expires']
                and all(owner[k] == v[k] for k in ('user', 'arm', 'version')), '无效可见')
        arms.setdefault(v['user'], v['arm'])
        visible[v['id']] = v
    require(owners.keys() == visible.keys() and arms == assigned, '分配和可见不一致')
    clicked = set()
    for action in distinct(snapshot['actions'], lambda r: r['fact']['id']):
        c = action['fact']
        if c['at'] < start:
            continue
        v = visible[c['exposure']]
        require(c['verified'] and action['action'] == 'CLICK' and action['version'] == period['version']
                and all(c[k] == v[k] for k in ('user', 'item', 'arm', 'traffic'))
                and v['at'] <= c['at'] < v['at'] + plan['horizon'], '点击不匹配')
        clicked.add(v['id'])
    users = defaultdict(lambda: [0, 0])
    for ref, v in visible.items():
        u = users[v['user']]
        u[0] += 1
        u[1] += int(ref in clicked)
    values = []
    for arm in ('v1', 'placebo' if key == 'aa' else 'onnx'):
        group = [u for user, u in users.items() if arms[user] == arm]
        require(len(group) == 200, '分组错误')
        values.append(arm_stats(group))
    (a, va), (b, vb) = values
    width = NormalDist().inv_cdf(1 - design['alpha']/2) * math.sqrt(va + vb)
    require((a, b) == (.25, .25 if key == 'aa' else .5), '黄金批比例改变')
    return dict(raw_diff=b-a, raw_lo=b-a-width, raw_hi=b-a+width,
                fallback=sum(v['requested'] == 'onnx' and v['served'] != 'onnx' for v in visible.values()))


def verify(root):
    def read(name, pin=None):
        data = (root / (name+'.json')).read_bytes()
        require(pin is None or hashlib.sha256(data).hexdigest() == pin, '冻结输入改变')
        return json.loads(data)
    trial, report = read('trial'), read('report')
    design = read('design', trial['design'])
    require(report['status'] == 'ISOLATED_ONLY' and report['conclusion'] == 'WITHHELD', '隔离报告越界')
    require(design['registered'] < design['aa']['start'] and design['ab']['end'] < trial['sealed'], '时序错误')
    result = {}
    for key in ('aa', 'ab'):
        result[key] = stage(read(key, trial[key]['observations']), trial[key], design, key)
        for metric, value in result[key].items():
            tolerance = 1e-5 if metric in ('raw_lo', 'raw_hi') else 1e-9
            require(math.isclose(report[key][metric], value, rel_tol=0, abs_tol=tolerance), key + ' ' + metric)
    return result


if __name__ == '__main__':
    print(json.dumps(verify(Path(sys.argv[1])), allow_nan=False))
