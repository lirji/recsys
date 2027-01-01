"""独立小流量故障轮。由控制台真实分钟采集器经回环适配器探测本轮网关，不复制测试签名。"""
import http.client
import http.server
import json
import subprocess
import sys
import threading
from contextlib import ExitStack
from pathlib import Path

from check_rank_rehearsal import HOST, READY, ROOT, Lab, require, run, validate


def exercise(lab, version, cache):
    marker = lab.out/'deny-membership'
    transitions = []
    failures = []
    reads = []

    class Health(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            if self.path != '/actuator/health':
                return self.send_error(404)
            # 标记由独占测试进程写入，HTTP 不接受控制命令或外部目标。
            deny = marker.exists()
            conn = http.client.HTTPConnection(HOST, lab.port, timeout=3)
            try:
                if deny != (transitions[-1] if transitions else False):
                    lab.sql('REVOKE SELECT ON experiment_membership FROM engine' if deny else
                            'GRANT SELECT ON experiment_membership TO engine')
                    transitions.append(deny)
                    lab.log('membership-select', denied=deny)
                conn.request('GET', READY, headers={'Authorization': 'Bearer '+lab.token, 'X-Pin': 'a'})
                response = conn.getresponse()
                body = response.read()
                member = response.getheader('X-Rehearsal-Instance')
                lab.log('health', key='service:membership', denied=deny, status=response.status,
                        release=version, boot=lab.boots['a'], pid=lab.nodes['a'].pid,
                        member=member, gateway=lab.nodes['edge'].pid, path=READY)
                reads.append((deny, response.status))
                require(member == 'a', '网关未命中指定成员')
                if deny:
                    require(500 <= response.status < 600, '注入未触达到就绪查询')
                else:
                    state = json.loads(body)
                    require(response.status == 200 and state['complete'] and state['ready'] == 2
                            and all(m['version']==version for m in state['members']), '成员未恢复')
                payload = json.dumps({'status': 'UP' if response.status==200 else 'DOWN'}).encode()
                self.send_response(response.status)
                self.send_header('Content-Type', 'application/json')
                self.send_header('Content-Length', str(len(payload)))
                self.end_headers()
                self.wfile.write(payload)
            except Exception as exc:
                # 适配器失败不能冒充指定的数据库故障。
                failures.append(type(exc).__name__)
                raise
            finally:
                conn.close()

    with http.server.HTTPServer((HOST, 0), Health) as server:
        worker = threading.Thread(target=server.serve_forever, daemon=True)
        worker.start()
        try:
            subprocess.run(['mvn', '-o', '-B', '-Dmaven.repo.local='+str(cache), '-pl', 'recsys-console',
                            '-am', 'test', '-Dsurefire.failIfNoSpecifiedTests=false', '-Dtest=Ops1IncidentProbe',
                            '-Dops1.port='+str(server.server_port), '-Dops1.marker='+str(marker)], cwd=ROOT, check=True)
        finally:
            server.shutdown()
            worker.join()
    require(not failures and transitions == [True,False,True,False], (failures, transitions))
    history = json.loads((lab.out/'incident-history.json').read_bytes())
    require([denied for denied, _ in reads] == [False,True,True,True,True,False,False,True,False,False],
            '探测次数或次序不符')
    require([s['outcome'] for s in history['signals']] == ['FAIL','FAIL','PASS','FAIL','PASS'], '信号不符')


def main(root, pin, bge, out, cache):
    cache = Path(cache).resolve(strict=True)
    require(cache.is_dir() and cache != (Path.home()/'.m2/repository').resolve(), '要求独占 Maven 缓存')
    with ExitStack() as stack:
        lab = Lab(Path(root).resolve(), pin, Path(bge).resolve(), Path(out).resolve(), stack)
        lab.log('revision', sha=run('git', 'rev-parse', 'HEAD'))
        lab.prepare()
        lab.start()
        version = lab.command(lab.initial)
        lab.snapshot('before', version)
        boots = lab.boots
        exercise(lab, version, cache)
        lab.snapshot('after', version)
        require(boots == lab.boots, '启动号已变')
        validate(lab.root, pin, lab.bge)
    lab.log('complete', batch=lab.net)


if __name__ == '__main__':
    main(*sys.argv[1:])
