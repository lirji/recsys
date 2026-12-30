"""08 用实测请求、后台心跳及恢复探针校验单窗。不接受预检窗口充当正式结果。"""
import argparse
from collections import Counter
import csv
import json
import math
from check_isolated_feed_load import stages
from pathlib import Path

KINDS = ('feed', 'feed', 'search', 'feed', 'ad', 'feed', 'search', 'feed', 'write', 'feed')


def require(ok, reason):
    if not ok:
        raise ValueError(reason)


def percentiles(values):
    ordered = sorted(values)
    return {str(p): ordered[math.ceil(p * len(ordered) / 100) - 1] if ordered else None for p in (50, 95, 99)}


def stats(rows):
    sent = [r for r in rows if r['status'] != 'notSent']
    ok = [r for r in sent if r['status'] == 'success']
    return dict(planned=len(rows), sent=len(sent), terminal=dict(Counter(r['status'] for r in rows)),
                successUs=percentiles([r['endUs'] - r['sentUs'] for r in ok]),
                allSentUs=percentiles([r['endUs'] - r['sentUs'] for r in sent]),
                lateUs=percentiles([r['sentUs'] - r['planUs'] for r in sent]),
                endToEndUs=percentiles([r['endUs'] - r['planUs'] for r in rows]))


def coverage(path, start):
    # 有效心跳须在每个十秒区间内，且相邻证明及首尾空档均不超过十秒。
    ticks = [tuple(map(int, line.split())) for line in path.read_text().splitlines()]
    active = [(t - start, n) for t, n, *_ in ticks if start <= t < start + 330000]
    times = [0, *(t for t, _ in active), 330000]
    require(len(active) >= 33 and all(0 <= b-a <= 10000 for a, b in zip(times, times[1:])), '后台覆盖中断')
    require(all(b[1] >= a[1] for a, b in zip(active, active[1:])) and active[-1][1] > active[0][1], '后台未推进')
    return dict(heartbeats=len(active), advanced=active[-1][1]-active[0][1],
                maxGapMs=max(b-a for a, b in zip(times, times[1:])))


def analyze(root):
    window = json.loads((root / 'windows.json').read_text())
    recovery = json.loads((root / 'recovery.json').read_text())
    rows, mode = window['rows'], window['mode']
    require(mode in ('alone', 'background', 'fault') and window['warmup'] == 60, '非正式窗口')
    require(len(rows) == 660, '缺请求')
    for i, r in enumerate(rows):
        require(r['seq'] == i and r['planUs'] == 500000*i and r['kind'] == KINDS[i % 10], '到达计划改变')
        require(r['endUs'] >= r['planUs'] and (r['sentUs'] == -1 if r['status'] == 'notSent'
                else r['planUs'] <= r['sentUs'] <= r['endUs']), '发出时间错误')
    measured = rows[60:]
    seconds = max(300, (max(r['endUs'] for r in measured)-30000000)/1e6)
    result = dict(mode=mode, warmup=stats(rows[:60]), total=stats(measured),
                  successRps=sum(r['status'] == 'success' for r in measured)/seconds,
                  delayed=window['delayed'], byKind={}, slices=[], activity={})
    if any('path' in r for r in rows):
        result['stages'] = stages([r for r in measured if r['kind'] == 'feed'])
        result['warmupStages'] = stages([r for r in rows[:60] if r['kind'] == 'feed'])
    for k in sorted(set(KINDS)):
        result['byKind'][k] = stats([r for r in measured if r['kind'] == k])
    for i in range(0, 600, 20):
        result['slices'].append({k: stats([r for r in measured[i:i+20] if r['kind'] == k])
                                 for k in sorted(set(KINDS))})
    if mode != 'alone':
        for name in ('builds', 'features'):
            result['activity'][name] = coverage(root / (name+'.log'), window['startMs'])
    require(window['delayed'] > 0 if mode == 'fault' else window['delayed'] == 0, '故障注入与分组不符')
    samples = recovery['samples']
    require(all('t'+str(t) in samples for t in range(0,330,10)), '运行指标缺失')
    require(samples['recovered'].get('recsys.recall.requests.active|VALUE') == 0, '存在未完成召回或缺少恢复证据')
    require(recovery['probes'] == ['success']*20 and recovery['writes'] == 66, '恢复或写入不符')
    result['passed'] = all(r['status'] == 'success' for r in rows)
    with (root/'channels.csv').open('w', newline='') as out:
        writer = csv.writer(out)
        writer.writerow(('phase', 'metric', 'value'))
        for phase, sample in samples.items():
            for k, v in sample.items():
                if k.startswith('recsys.recall.channel|'):
                    writer.writerow((phase, k, v))
    (root/'report.json').write_text(json.dumps(result, sort_keys=True, indent=2))
    return result


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('directory', type=Path)
    report = analyze(parser.parse_args().directory)
    print(json.dumps({k:v for k,v in report.items() if k!='slices'}))
    raise SystemExit(0 if report['passed'] else 1)
