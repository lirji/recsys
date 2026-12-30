"""08 只分析独占网关用例生成的匿名请求账，无发往外部目标的能力。"""
import argparse
from collections import Counter
import json
import math
from pathlib import Path


def summarize(events):
    if len(events) != 600 or sorted(row['seq'] for row in events) != list(range(600)):
        raise ValueError('请求账不完整')
    counts = Counter()
    latency, success, lateness = [], [], []
    for row in events:
        status = row['status']
        if status not in ('success', 'timeout', 'refused', 'error', 'notSent'):
            raise ValueError('未知终态')
        counts[status] += 1
        if row['planUs'] != 500000 * row['seq']:
            raise ValueError('计划频率漂移')
        if status == 'notSent':
            continue
        if not row['endUs'] >= row['sentUs'] >= row['planUs']:
            raise ValueError('时间顺序异常')
        lateness.append(row['sentUs'] - row['planUs'])
        latency.append(row['endUs'] - row['sentUs'])
        if status == 'success':
            if row['items'] != 3 or row['distinct'] != 3 or row['newExposures'] != 3:
                raise ValueError('缺位、重复物品或曝光复用')
            success.append(latency[-1])

    def percentiles(xs):
        values = sorted(xs)
        return {str(p): values[math.ceil(p * len(values) / 100) - 1] if values else None for p in (50, 95, 99)}

    elapsed = max(300_000_000, max(row['endUs'] for row in events))
    return dict(planned=600, sent=len(latency), terminal=dict(counts), successRps=len(success)*1e6/elapsed,
                successUs=percentiles(success), allSentUs=percentiles(latency), lateUs=percentiles(lateness),
                full=len(success) == 600, capacity='MEASURED')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('events', type=Path)
    args = parser.parse_args()
    result = summarize(json.loads(args.events.read_text()))
    print(json.dumps(result, allow_nan=False))
    raise SystemExit(0 if result['full'] else 1)
