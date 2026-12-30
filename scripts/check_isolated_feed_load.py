"""08 只分析独占网关用例生成的匿名请求账，无发往外部目标的能力。"""
import argparse
from collections import Counter
import json
import math
from pathlib import Path


def summarize(events):
    if len(events) != 600 or sorted(row['seq'] for row in events) != list(range(600)):
        raise ValueError('请求账不完整')
    counts, http = Counter(), Counter()
    extended = any('httpCode' in row for row in events)
    latency, success, lateness = [], [], []
    for row in events:
        status = row['status']
        if extended:
            code = row.get('httpCode')
            if type(code) is not int or not (code == 0 or 100 <= code <= 599):
                raise ValueError('HTTP 状态码缺失或无效')
            if code == 200:
                if status != 'malformed':
                    size, unique, fresh = (row[k] for k in ('items', 'distinct', 'newExposures'))
                    expected = ('empty' if size == 0 else 'wrongSize' if size != 3 else 'duplicate' if unique != 3
                                else 'exposure' if fresh != 3 else 'success')
                    if status != expected:
                        raise ValueError('返回计数与结果矛盾')
            elif code == 0:
                if status not in ('notSent', 'transport', 'timeout'):
                    raise ValueError('缺少 HTTP 响应')
            elif status != ('refused' if code in (429, 503) else 'httpError'):
                raise ValueError('HTTP 终态不匹配')
            http[code] += 1
        elif status not in ('success', 'timeout', 'refused', 'error', 'notSent'):
            raise ValueError('未知终态')
        counts[status] += 1
        if row['planUs'] != 500000 * row['seq']:
            raise ValueError('计划频率漂移')
        if status == 'notSent':
            if row['sentUs'] != -1 or row['endUs'] < row['planUs']:
                raise ValueError('未发送记录不符')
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
    return dict(planned=600, sent=len(latency), terminal=dict(counts), http=dict(http), successRps=len(success)*1e6/elapsed,
                successUs=percentiles(success), allSentUs=percentiles(latency), lateUs=percentiles(lateness),
                full=len(success) == 600, capacity='MEASURED')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('events', type=Path)
    args = parser.parse_args()
    result = summarize(json.loads(args.events.read_text()))
    print(json.dumps(result, allow_nan=False))
    raise SystemExit(0 if result['full'] else 1)
