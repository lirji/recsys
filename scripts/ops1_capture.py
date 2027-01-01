"""在 s3 本机独占副本上采集引擎 Timer 原文和网关交付，最后串行演练故障。"""
import http.client
import sys
import time
from contextlib import ExitStack
from pathlib import Path

from check_rank_rehearsal import HOST, READY, Lab, require, run, validate

TIMER = 'recsys_recommend_duration_seconds_'


class WindowLab(Lab):
    """跨过 ServingWindow 的分钟淘汰边界时，按进程累计计数核对每批增量。"""

    def snapshot(self, stage, version):
        # 沿用 s3 对成员、版本、启动号与模型的全部检查，短窗统计保留在事件原文。
        super().snapshot(stage, version)
        totals = {}
        for name in 'ab':
            requested = adopted = 0
            for row in self.metrics(name):
                if row.startswith('recsys_rank_total{') and 'requested="onnx"' in row:
                    count = float(row.split()[-1])
                    require(count.is_integer() and count >= 0, '非法推理计数')
                    requested += int(count)
                    if 'served="onnx"' in row:
                        adopted += int(count)
            totals[name] = requested, adopted
        return totals


def scrape(lab, name):
    conn = http.client.HTTPConnection(HOST, lab.ports[name], timeout=3)
    try:
        conn.request('GET', '/actuator/prometheus')
        response = conn.getresponse()
        require(response.status == 200, response.status)
        rows = [line for line in response.read().decode().splitlines()
                if line.startswith((TIMER+'bucket{', TIMER+'count{'))]
        require(any(line.startswith(TIMER+'bucket{') for line in rows), '无直方图')
        return rows
    finally:
        conn.close()


def window(lab, version):
    lab.ids, lab.traces = set(), set()
    lab.pages('warmup', version, [('a', 7), ('b', 10)])
    boots = lab.boots
    start = time.monotonic()
    epoch = time.time_ns() // 1000000
    for index in range(61):
        deadline = start + 15 * index
        time.sleep(max(0, deadline-time.monotonic()))
        for name in 'ab':
            since = time.time_ns() // 1000000
            rows = scrape(lab, name)
            require(lab.boots == boots and lab.nodes[name].poll() is None, '进程变更')
            lab.log('scrape', instance=name, release=version, boot=boots[name],
                    atMs=epoch+15000*index, startedMs=since, rows=rows)
            require(time.monotonic()-deadline < 3, '采集迟到')
        if index < 60:
            lab.pages(f'interval-{index}', version, [('a', 1+index % 10), ('b', 11+index % 10)])
    require(lab.boots == boots, '启动号变更')


def faults(lab, version):
    marker = lab.out/'fault/revoked'
    marker.touch()
    try:
        lab.request(READY, status=403)
    finally:
        marker.unlink()
    lab.snapshot('access-restored', version)
    lab.sql('REVOKE SELECT ON experiment_membership FROM engine')
    try:
        for i in range(2):
            conn = http.client.HTTPConnection(HOST, lab.port, timeout=10)
            try:
                conn.request('GET', READY, headers={'Authorization': 'Bearer '+lab.token, 'X-Pin': 'a'})
                response = conn.getresponse()
                response.read()
                lab.log('db-denied', status=response.status, member='a', boot=lab.boots['a'],
                        release=version, pid=lab.nodes['a'].pid, path=READY)
                require(response.status >= 400, '缺失依赖仍然成功')
            finally:
                conn.close()
    finally:
        lab.sql('GRANT SELECT ON experiment_membership TO engine')
    lab.snapshot('db-restored', version)
    lab.remove('b', lab.nodes['b'])
    try:
        scrape(lab, 'b')
    except ConnectionRefusedError:
        lab.log('unknown', instance='b', reason='scrape-refused')
    else:
        raise ValueError('应检测到缺样')


def main(root, pin, bge, out):
    with ExitStack() as stack:
        lab = WindowLab(Path(root).resolve(), pin, Path(bge).resolve(), Path(out).resolve(), stack)
        lab.log('revision', sha=run('git', 'rev-parse', 'HEAD'))
        lab.prepare()
        lab.start()
        version = lab.command(lab.initial)
        window(lab, version)
        faults(lab, version)
        validate(lab.root, pin, lab.bge)
    lab.log('complete', delivered=len(lab.ids))


if __name__ == '__main__':
    main(*sys.argv[1:])
