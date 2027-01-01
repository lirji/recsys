"""从 ops1_capture 的脱敏指标重建同期窗口。拒绝异版、换进程、错误交付和缺样。"""
import argparse
import json
import math
import re
from bisect import bisect_left
from pathlib import Path

from batch2_observation import compare, quantile
from check_rank_rehearsal import require

# 只接受本次主动探测的单一 ONNX 成功序列。额外标签组合也会使分母不可比。
LINE = re.compile(r'recsys_recommend_duration_seconds_(bucket|count)\{cold="false",'
                  r'outcome="ok",rank="onnx",(?:le="([^"]+)",)?\} (\d+)(?:\.0)?')


def histogram(lines):
    buckets = {}
    count = None
    for line in lines:
        match = LINE.fullmatch(line)
        require(match, '指标格式、标签或结果改变')
        kind, label, value = match.groups()
        if kind == 'count':
            require(count is None and label is None, '重复分母')
            count = int(value)
        else:
            bound = float(label) if label else 0
            require(bound > 0 and bound not in buckets and
                    (math.isfinite(bound) or label == '+Inf'), '重复或无效上界')
            buckets[bound] = int(value)
    require(count is not None and buckets.get(math.inf) == count, '末桶与分母不符')
    bounds = sorted(buckets)
    return [b*1000 for b in bounds[:-1]], [buckets[b] for b in bounds]


def observed(bounds, cumulative):
    # 独立用首尾增量计算，交给 compare 按每个时隙的增量逐一复核。
    n = cumulative[-1]
    require(n > 0, '主动探测没有流量')

    def percentile(p):
        rank = n*p
        i = bisect_left(cumulative, rank)
        if i == len(bounds):
            return bounds[-1]
        left, prior = (bounds[i-1], cumulative[i-1]) if i else (0, 0)
        return left + (bounds[i]-left)*(rank-prior)/(cumulative[i]-prior)

    return dict(requests=n, qps=n/900, errorRate=0, p95=percentile(.95), p99=percentile(.99))


def pooled(samples, first, last):
    a, b, c, d = (samples[i]['buckets'] for i in (first*2, first*2+1, last*2, last*2+1))
    return [x+y-u-v for u,v,x,y in zip(a,b,c,d,strict=True)]


def latency_warning(window):
    """在校验通过的主动窗上按现有 RecommendLatencyP99High 规则复算，不推定通知送达。"""
    p99 = [quantile(window['boundsMs'], pooled(window['samples'], i, i+20), .99) for i in range(41)]
    longest = current = 0
    for value in p99:
        current = current+1 if value > 200 else 0
        longest = max(longest,current)
    # 首个越限点启动计时，持续满五分钟需要 21 个连续点。
    return dict(windows=len(p99), minMs=min(p99), maxMs=max(p99),
                sustainedSeconds=max(0,longest-1)*15, high=longest>=21)


def export(events):
    scrapes = [e for e in events if e['event']=='scrape']
    require(len(scrapes) == 122, '窗口不完整')
    release, start = scrapes[0]['release'], scrapes[0]['atMs']
    boots = {e['instance']: e['boot'] for e in scrapes[:2]}
    require(set(boots) == {'a','b'} and all(boots.values()) and boots['a'] != boots['b'], '身份冲突')
    bounds, _ = histogram(scrapes[0]['rows'])
    samples = []
    for index, event in enumerate(scrapes):
        step, pos = divmod(index, 2)
        member = 'ab'[pos]
        at = start+step*15000
        require(event['instance']==member and event['boot']==boots[member], '成员变更')
        require(event['atMs']==at and at-100 <= event['startedMs'] <= event['at']*1000 < at+3000, '缺样或迟到')
        edges, values = histogram(event['rows'])
        require(bounds==edges and values[-1]==1+step, '桶边界或请求分母改变')
        samples.append(dict(instance=member, release=event['release'], atMs=at, buckets=values, errors=0))
    delta = pooled(samples, 0, 60)
    window = dict(release=release, instances=['a','b'], fromMs=start, toMs=start+900000,
                  boundsMs=bounds, samples=samples, observed=observed(bounds,delta))
    compare(window)
    traces, ids, requests, artifacts = set(), set(), set(), set()
    for event in events:
        if event['event'] != 'request' or event['stage'] == 'warmup':
            continue
        name, page, decision = event['member'], event['page'], event['decision']
        step = int(event['stage'].removeprefix('interval-'))
        require(0 <= step < 60 and scrapes[step*2+1]['at'] <= event['at'] < scrapes[step*2+2]['at']
                and event['boot']==boots[name] and (step,name) not in requests, '请求不在该部署采集区间内')
        require(decision['requested']==decision['served']=='onnx' and decision['reason']=='ok' and page['traceId']
                and event['generation'] and decision['artifact'] and decision['user']==page['userId']
                and len(page['items'])==3 and len({i['itemId'] for i in page['items']})==3, '非正常页')
        artifacts.add((event['generation'],decision['artifact']))
        traces.add(page['traceId'])
        requests.add((step,name))
        for pos,(item,row) in enumerate(zip(page['items'],event['delivery'],strict=True),1):
            require(row['experiment_version']==release and row['requested']==row['served']=='onnx'
                    and row['reason']=='ok' and row['position']==pos and item['exposureId']
                    and row['item_id']==item['itemId'] and row['exposure_id']==item['exposureId']
                    and row['user_id']==page['userId'] and row['artifact']==decision['artifact'], '交付不符')
            ids.add(item['exposureId'])
    require(len(artifacts)==1, '特征代或排序制品发生变化')
    require(len(requests)==len(traces)==120 and len(ids)==360, '网关或曝光分母异常')
    return window


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('events', type=Path)
    parser.add_argument('output', type=Path)
    args = parser.parse_args()
    result = export([json.loads(line) for line in args.events.read_text().splitlines()])
    with args.output.open('x') as output:
        json.dump(result, output, allow_nan=False)
    print(json.dumps(dict(observed=result['observed'], latency5m=latency_warning(result))))
