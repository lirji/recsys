"""19 独立复算两台实例完整 15 分钟的累计桶增量。仅接收脱敏文件，不查询共享监控。"""
import argparse
import json
import math
from pathlib import Path


def require(ok):
    if not ok:
        raise ValueError('缺样、桶计数或观测口径不一致')


def quantile(bounds, cumulative, p):
    # 最末一桶为正无穷。未触达有限上界时只能报告前一桶上界。
    target = cumulative[-1]*p
    low, count = 0, 0
    for high, end in zip(bounds, cumulative):
        if end >= target:
            return low + (high-low)*(target-count)/(end-count)
        low, count = high, end
    return bounds[-1]


def reference(window):
    hosts, bounds, start = window['instances'], window['boundsMs'], window['fromMs']
    require(type(start) is int and start >= 0 and window['toMs'] == start+900000)
    require(len(hosts) == 2 and all(isinstance(h, str) and h for h in hosts) and len(set(hosts)) == 2)
    require(bounds and all(type(n) in (float, int) and math.isfinite(n) and n > 0 for n in bounds)
            and bounds == sorted(set(bounds)))
    samples = {}
    for row in window['samples']:
        key = row['instance'], row['atMs']
        require(key not in samples and row['release'] == window['release'] and window['release'])
        c = row['buckets']
        require(len(c) == len(bounds)+1 and sorted(c) == c and
                all(type(n) is int and n >= 0 for n in [*c, row['errors']]) and row['errors'] <= c[-1])
        samples[key] = (c, row['errors'])
    require(len(samples) == 122)
    totals, errors = [0]*(len(bounds)+1), 0
    for host in hosts:
        previous = None
        for at in range(start, start+900001, 15000):
            require((host, at) in samples)
            current, count = samples[host, at]
            if previous is not None:
                delta = [x-y for x, y in zip(current, previous)]
                require(delta == sorted(delta) and delta[0] >= 0 and 0 <= count-last <= delta[-1])
                totals = [a+b for a,b in zip(totals, delta)]
                errors += count-last
            previous, last = current, count
    n = totals[-1]
    return dict(requests=n, qps=n/900, errorRate=errors/n if n else None,
                p95=quantile(bounds, totals, .95) if n else None,
                p99=quantile(bounds, totals, .99) if n else None)


def compare(window):
    expected = reference(window)
    actual = window['observed']
    require(set(actual) == set(expected))
    for key, value in expected.items():
        observed = actual[key]
        if value is None:
            require(observed is None)
        elif key == 'requests':
            require(type(observed) is int and value == observed)
        else:
            require(type(observed) in (float, int) and math.isclose(observed, value, rel_tol=1e-9, abs_tol=1e-9))
    return expected


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('window', type=Path)
    print(json.dumps(compare(json.loads(parser.parse_args().window.read_text())), allow_nan=False))
