"""广告专项仅运行仓库固定测试宿主。每次独占编译输出、进程组和容器标签。"""
import json
import os
import signal
import subprocess
from pathlib import Path

PROJECT = Path(__file__).resolve().parents[1]
LABEL = 'recsys.batch2.ad'


def require(value):
    if not value:
        raise ValueError('专项观察不符')


def marker(resources, key):
    return resources['runId'] + '-' + key.replace('/', '-')


def remaining_case(resources, rows):
    """即使进程在第一条观察前退出，仍能从绑定定位其独占资源。"""
    binding = rows[0]['binding']
    tag = marker(resources, binding['item']+'/'+binding['case'])
    pending = []
    for command in ('ps -aq --no-trunc', 'volume ls -q', 'network ls -q --no-trunc'):
        pending.extend(subprocess.check_output(['docker', *command.split(), '--filter', 'label='+LABEL+'='+tag],
                                              text=True, timeout=20).splitlines())
    for line in subprocess.check_output(['ps', 'axww', '-o', 'pid=,command='], text=True, timeout=10).splitlines():
        if '/host-'+tag+'/' in line or '/host-'+tag+os.pathsep in line:
            pending.append(line.split()[0])
    return pending


def launch(key, root, resources, emit, modules, name):
    """通过标准输出实时传递去敏事实，保留私有调试日志，失败不重投业务。"""
    tag = marker(resources, key)
    directory = root / ('host-'+tag)
    directory.mkdir(mode=0o700)
    env = {k: v for k, v in os.environ.items()
           if k in ('HOME','PATH','USER','TMPDIR','LANG','JAVA_HOME')}
    env['JAVA_TOOL_OPTIONS'] = '-XX:ActiveProcessorCount=2 -Dapi.version=1.40'
    host = PROJECT / 'scripts' / (name.split('.')[-1]+'.java')
    mvn = ['mvn','-B','-o','-Dmaven.repo.local='+resources['m2'],'-DskipTests','-pl',','.join(modules),
           '-am','package','dependency:build-classpath','-Dmdep.outputFile=target/ad-deps.txt','-DincludeScope=test']
    with (directory/'log').open('x') as log:
        subprocess.run(mvn, env=env, cwd=PROJECT, stdout=log, stderr=subprocess.STDOUT, timeout=480, check=True)
        paths = [str(directory)]
        for mod in modules:
            target = PROJECT / mod / 'target'
            paths.extend([str(target/'test-classes'),str(target/'classes')])
            paths.extend((target/'ad-deps.txt').read_text().strip().split(os.pathsep))
            if mod == modules[0]:
                child = os.pathsep.join(paths)
        cp = os.pathsep.join(p for p in dict.fromkeys(paths) if len(modules)==1 or '/test-support/' not in p)
        sources=[host]
        if host.name=='Batch2UpliftHost.java':
            sources.append(host.with_name('Batch2TradeHost.java'))
        subprocess.run(['javac','-proc:none','-cp',cp,'-d',str(directory),*map(str,sources)], env=env,
                       timeout=90, stdout=log, stderr=subprocess.STDOUT, check=True)
        cmd = ['java','-Xmx768m','-Dsurefire.test.class.path='+child,'-cp',cp,name,key,str(directory),tag,str(resources['data'])]
        proc = subprocess.Popen(cmd, env=env, cwd=PROJECT/modules[0], stdout=subprocess.PIPE,
                                stderr=subprocess.STDOUT, start_new_session=True, text=True)
        def expire(*_):
            raise TimeoutError('专项超时')
        previous = signal.signal(signal.SIGALRM, expire)
        signal.alarm(2200)
        try:
            with proc.stdout:
                for line in proc.stdout:
                    if line.startswith('BATCH2 '):
                        stage, data = json.loads(line[7:])
                        emit(stage, data)
                    else:
                        log.write(line)
            if proc.wait():
                raise RuntimeError('专项宿主失败')
        finally:
            signal.alarm(0)
            signal.signal(signal.SIGALRM, previous)
            if proc.poll() is None:
                os.killpg(proc.pid, signal.SIGTERM)
                try:
                    proc.wait(timeout=30)
                except subprocess.TimeoutExpired:
                    os.killpg(proc.pid, signal.SIGKILL)
                    proc.wait()


def recovery_host(stage, ctx, module, name):
    """恢复只接收协调器已创建的独占本机端点。连接参数通过私有管道传入。"""
    import uuid
    state = ctx['state']
    if stage == 'cleanup':
        close = state.pop('adClose', None)
        if close:
            close()
        return {}
    require(stage in ('seed','delta','replay','read') and ctx['mode'] in ('grpc','in-process'))
    require(str(uuid.UUID(ctx['runId']))==ctx['runId'] and ctx['domain'] in ('catalog','billing'))
    for db in ctx['shards']:
        require(db['PGHOST']=='127.0.0.1' and 1024<int(db['PGPORT'])<=65535
                and db['PGDATABASE']==ctx['domain'] and db['PGUSER']=='writer_'+ctx['domain'])
    if stage=='seed':
        root=ctx['root']
        tag=ctx['runId']+'-'+ctx['domain']
        folder=root/('host-'+tag)
        folder.mkdir(mode=0o700)
        env={k:v for k,v in os.environ.items() if k in ('HOME','TMPDIR','USER','PATH','LANG','JAVA_HOME')}
        env['JAVA_TOOL_OPTIONS']='-XX:ActiveProcessorCount=2 -Dapi.version=1.40'
        stream=ctx['stack'].enter_context((folder/'process.log').open('x'))
        subprocess.run(['mvn','-B','-o','-Dmaven.repo.local='+str(ctx['m2']),'-DskipTests','-pl',module,
                        '-am','package','dependency:build-classpath','-Dmdep.outputFile=target/ad-deps.txt',
                        '-DincludeScope=test'],cwd=PROJECT,env=env,stdout=stream,stderr=subprocess.STDOUT,
                       check=True,timeout=480)
        target=PROJECT/module/'target'
        cp=os.pathsep.join([str(folder),str(target/'test-classes'),str(target/'classes'),
                            (target/'ad-deps.txt').read_text().strip()])
        sources=[PROJECT/'scripts'/(name.split('.')[-1]+'.java')]
        if ctx['domain']=='billing':
            sources.append(PROJECT/'scripts'/'Batch2FinanceHost.java')
        subprocess.run(['javac','-proc:none','-cp',cp,'-d',str(folder),*map(str,sources)],
                       env=env,stdout=stream,stderr=subprocess.STDOUT,timeout=60,check=True)
        proc=subprocess.Popen(['java','-Xmx512m','-cp',cp,name,tag],env=env,cwd=PROJECT/module,
                              start_new_session=True,stdin=subprocess.PIPE,stdout=subprocess.PIPE,
                              stderr=stream,text=True)
        def close():
            if proc.poll() is None:
                proc.stdin.close()
                try:
                    proc.wait(timeout=30)
                except subprocess.TimeoutExpired:
                    os.killpg(proc.pid,signal.SIGTERM)
                    proc.wait(timeout=20)
            proc.stdout.close()
            require(proc.returncode==0)
        ctx['stack'].callback(close)
        state.update(adProc=proc,adStream=stream,adClose=close)
    proc=state['adProc']
    proc.stdin.write(json.dumps(dict(stage=stage,site=ctx['site'],mode=ctx['mode'],phase=ctx['phase'],
                                     shards=ctx['shards']))+'\n')
    proc.stdin.flush()
    def expire(*_):
        raise TimeoutError('恢复阶段超时')
    previous=signal.signal(signal.SIGALRM,expire)
    signal.alarm(360)
    try:
        for line in proc.stdout:
            if line.startswith('BATCH2 '):
                return json.loads(line[7:])
            state['adStream'].write(line)
        raise RuntimeError('恢复宿主提前退出')
    finally:
        signal.alarm(0)
        signal.signal(signal.SIGALRM,previous)
