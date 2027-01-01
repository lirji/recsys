"""41 隔离图案生命周期。只用本地清单生成的样板，不接收任意 URL、图片或恢复库。"""
from contextlib import contextmanager
import hashlib
import http.client
import json
from pathlib import Path
import secrets
import subprocess
import time
import uuid

from batch2_search import (PROJECT, build, check, database, digest, docker, document, encoded,
                           owner, redis_service, remaining_case, word)
from prepare_local_posters import build as posters

SCENARIOS = {
    '41/cross-node': dict(requires=[],fault=None),
    '41/delete': dict(requires=['41/cross-node'],fault='IMAGE_NODE_DISCONNECTED'),
    '41/limits': dict(requires=[],fault=None),
}
ITEMS = [10,11,12,13]


def inputs(root,scope='test',shared=True,ttl=5):
    docs = [document(i,word('海上图案'+str(i))) for i in ITEMS]
    snapshot = digest(docs)
    manifest = posters(scope,snapshot,ITEMS,len(ITEMS),60,time.time_ns()//1000000)
    pin = digest(manifest)
    (root/'posters.json').write_bytes(encoded(manifest))
    (root/'image.json').write_bytes(encoded(dict(pin=pin,scope=scope,dataset=snapshot,shared=shared,ttl=ttl)))
    (root/'catalog.json').write_bytes(encoded(docs))
    (root/'inputs.json').write_bytes(encoded(dict(snapshot=snapshot)))
    return manifest


def stop(process):
    if process.stdin and not process.stdin.closed:
        process.stdin.close()
    try:
        process.wait(timeout=8)
    except subprocess.TimeoutExpired:
        process.terminate()
        process.wait(timeout=6)


@contextmanager
def node(root,env,command,label,seed):
    control=secrets.token_hex(20)
    with (root/(label+'.log')).open('x+') as log:
        process=subprocess.Popen([*command,root,'seed' if seed else 'attach'],env=dict(env,CONTROL=control),
                                 stdin=subprocess.PIPE,stdout=log,stderr=subprocess.STDOUT,start_new_session=True)
        try:
            with Path(log.name).open() as reader:
                deadline=time.monotonic()+60
                while time.monotonic()<deadline:
                    line=reader.readline()
                    if line.startswith('READY '):
                        info=json.loads(line[6:])
                        break
                    if process.poll() is not None:
                        raise RuntimeError('图片宿主未启动')
                    if not line:
                        time.sleep(.05)
                else:
                    raise RuntimeError('图片宿主超时')
            check(process.pid==info['pid'] and type(info['port']) is int and 0<info['port']<65536)

            def call(op,key,slot=0):
                channel=http.client.HTTPConnection('127.0.0.1',info['port'],timeout=60)
                try:
                    channel.request('POST','/exercise',encoded(dict(op=op,id=str(key),slot=slot)),
                                    {'X-Run':control,'Content-Type':'application/json'})
                    result=channel.getresponse()
                    check(result.status==200)
                    return json.loads(result.read())
                finally:
                    channel.close()
            yield process,info,call
        finally:
            stop(process)


def cycle(root,env,command,emit,pg_id,redis_id,shared):
    manifest=inputs(root,shared=shared,ttl=90)
    with node(root,env,command,'a',True) as (_,a,first),node(root,env,command,'b',False) as (_,b,second):
        emit('ready',dict(manifest=manifest,hosts=[a,b],postgres=pg_id,redis=redis_id))
        samples=[]
        for i in range(4):
            if i:
                time.sleep(1.05)
            key=uuid.uuid4()
            write,read=(first,second) if i%2==0 else (second,first)
            sample=dict(upload=write('upload',key,i),read=read('read',key),foreign=read('foreign',key),
                        wrong=read('wrong',key))
            if shared:
                sample.update(pure=read('pure',key),mixed=read('mixed',key))
            sample['remove']=read('delete',key) if shared else write('delete',key)
            samples.append(sample)
        emit('observed',dict(samples=samples))

def delete_case(root,env,command,emit,pg_id,redis_id):
    manifest=inputs(root)
    key=uuid.uuid4()
    with node(root,env,command,'a',True) as (proc,a,first),node(root,env,command,'b',False) as (_,b,second):
        upload=first('upload',key)
        read=second('read',key)
        emit('ready',dict(target=pg_id,manifest=manifest,hosts=[a,b],redis=redis_id,upload=upload,read=read))
        stop(proc)
        emit('fault',dict(target=pg_id,fault='IMAGE_NODE_DISCONNECTED',effective=proc.poll() is not None,
                          stopped=a['pid'],exit=proc.poll()))
        remove=second('delete',key)
        after=second('state',key)
        emit('observed',dict(target=pg_id,remove=remove,after=after))
        with node(root,env,command,'restart',False) as (replacement,restart,retry):
            emit('disabled',dict(target=pg_id,effective=replacement.poll() is not None,host=restart))
            replay=retry('upload',key)
            stale=second('pure',key)
            other=uuid.uuid4()
            first_delete=retry('delete',other)
            time.sleep(1.05)
            delayed=second('upload',other)
            live=uuid.uuid4()
            fresh=retry('upload',live)
            seen=second('read',live)
            late=second('late',live)
            time.sleep(1.05)
            interrupted=retry('during',uuid.uuid4())
            denied=second('read',live)
            grant=second('grant',key)
            recovered=retry('text',key)
            expiring=uuid.uuid4()
            expiry=second('upload',expiring)
            # 限本轮新建 PG。禁止新连接后中止当前库已有连接；通过专用维护库恢复。
            def admin(sql):
                check(docker('inspect','-f','{{index .Config.Labels "rx.search"}}',pg_id)==env['OWNER'])
                return docker('exec',pg_id,'psql','-X','-v','ON_ERROR_STOP=1','-U','postgres','-d','template1','-Atc',sql)
            try:
                admin('ALTER DATABASE postgres ALLOW_CONNECTIONS false')
                admin("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname='postgres'")
                outage=retry('read',expiring)
            finally:
                admin('ALTER DATABASE postgres ALLOW_CONNECTIONS true')
            # 用数据库时钟和被动查询观察定时清理，不主动调用清理方法或缩短保留期。
            end=time.monotonic()+650
            expired=purged=None
            reconnect_until=time.monotonic()+20
            connected=False
            while time.monotonic()<end:
                state=second('state',expiring)
                if state['state']=='RECONNECTING':
                    check(not connected and time.monotonic()<reconnect_until)
                    time.sleep(1)
                    continue
                connected=True
                if state['state']=='EXPIRED' and not expired:
                    expired=state
                if state['state']=='ABSENT':
                    purged=state
                    break
                time.sleep(1)
            check(expired and purged)
            result=dict(target=pg_id,healthy=recovered.get('code')==200,replay=replay,stale=stale,
                        firstDelete=first_delete,delayed=delayed,fresh=fresh,seen=seen,late=late,
                        during=interrupted,denied=denied,grant=grant,text=recovered,expiry=expiry,
                        outage=outage,expired=expired,purged=purged)
            (root/'image-lifecycle.json').write_bytes(encoded(result))
            emit('recovered',result)

def run_case(key,root,resources,emit):
    check(key in SCENARIOS)
    case=key.split('/')[1]
    label=owner(resources['runId'],case)
    base,command=build(root,resources['m2'],label,'Batch2ImageHost')
    results={}
    phases={'cross-node':['local','shared'],'limits':['limits','quota'],'delete':['delete']}
    for phase in phases[case]:
        home=root/phase
        home.mkdir(mode=0o700)
        with database(label) as (pg,pg_id), redis_service(label) as (port,redis_id):
            env=dict(base,**pg,REDIS_PORT=port,OWNER=label)
            if phase=='delete':
                delete_case(home,env,command,emit,pg_id,redis_id)
                return
            if phase in ('local','shared'):
                results[phase]={}
                cycle(home,env,command,lambda stage,data:results[phase].update({stage:data}),
                      pg_id,redis_id,phase=='shared')
            else:
                manifest=inputs(home,ttl=120)
                with node(home,env,command,'limits',True) as (_,host,call):
                    results[phase]=dict(ready=dict(postgres=pg_id,redis=redis_id,hosts=[host],manifest=manifest),
                                        observed=call(phase,uuid.uuid4()))
    (root/'image-lifecycle.json').write_bytes(encoded(results))
    for stage in ('ready','observed'):
        emit(stage,{k:v[stage] for k,v in results.items()})


def verify_hosts(ready,count):
    manifest=ready['manifest']
    check(manifest==posters('test',digest([document(i,word('海上图案'+str(i))) for i in ITEMS]),
                            ITEMS,4,60,manifest['expiresAt']-3600000))
    hosts=ready['hosts']
    check(len(hosts)==count==len({h['pid'] for h in hosts})==len({h['port'] for h in hosts}))
    check(all(h['pin']==digest(manifest) and h['samples']==4 and h['start']>0
              and 0<h['port']<65536 and h['pid']>0 for h in hosts))
    pg=ready.get('target',ready.get('postgres'))
    check(len(ready['redis'])==64 and len(pg)==64 and ready['redis']!=pg)


def verify_cycle(ready,observed,shared):
    verify_hosts(ready,2)
    samples=observed['samples']
    check(len(samples)==4)
    for i,row in enumerate(samples):
        a,b=ready['hosts'][i%2]['pid'],ready['hosts'][1-i%2]['pid']
        upload,read=row['upload'],row['read']
        check(upload['pid']==a and read['pid']==b and upload['code']==200 and upload['state']=='READY'
              and upload['cache']=='no-store' and row['foreign']['code']==row['wrong']['code']==404
              and row['remove']['state']=='DELETED')
        if shared:
            check(read['state']=='READY' and read['code']==200 and read['expires']==upload['expires']
                  and read['cache']=='no-store' and row['pure']['ids'][0]==ITEMS[i]
                  and row['pure']['routes']==['OFF','OK'] and row['mixed']['routes']==['OK','OK']
                  and ITEMS[i] in row['mixed']['ids'] and row['mixed']['pid']==row['pure']['pid']==b)
        else:
            check(read['code']==404)


def verify_limits(raw):
    check(raw['rate']==[200,200,200,429] and 0<raw['elapsed']<1000 and raw['reset']==200
          and raw['tamper']==400 and raw['inserted']==29 and raw['count']==32
          and sorted(raw['subject'])==sorted(raw['scope'])==[200,429] and raw['interleaved'][0]==200
          and raw['interleaved'][1] in (200,429) and raw['after']==31+(raw['interleaved'][1]==200)
          and raw['deleted']['state']=='DELETED' and raw['deleted']['retained']==0)
    check([t[0] for t in raw['ttl']]==[4,5,90,120,121])
    for t in raw['ttl']:
        if 5<=t[0]<=120:
            check(t[1]<=t[2]-1000*t[0]<=t[3])
        else:
            check(t[1]=='IllegalArgumentException')
    for mode in ['query','compressed','filename','multipart','type']:
        check(raw['edge'][mode]==[400,0])
    for length in (196607,196608,196609):
        for chunked in ('true','false'):
            check(raw['edge'][str(length)+'-'+chunked]==([200,length] if length<=196608 else [400,0]))


def verify_deletion(rows):
    ready,fault,observed,disabled,result=rows
    verify_hosts(ready,2)
    a,b=ready['hosts']
    check(ready['upload']['pid']==a['pid']==fault['stopped'] and ready['read']['pid']==b['pid']
          and ready['read']['state']==ready['upload']['state']=='READY' and fault['exit']==0
          and observed['remove']['pid']==b['pid'] and observed['remove']['state']=='DELETED'
          and observed['after']['state']=='DELETED' and observed['after']['retained']==0)
    restart=disabled['host']
    check(restart['pid'] not in (a['pid'],b['pid']) and restart['start']>a['start']
          and restart['pin']==a['pin'] and result['replay']['pid']==restart['pid']
          and result['replay']['expires']==ready['upload']['expires'] and result['replay']['state']=='DELETED'
          and result['firstDelete']['state']==result['delayed']['state']=='DELETED'
          and result['stale']['code']==result['late']['code']==404 and result['denied']['code']==403
          and result['fresh']['state']==result['seen']['state']=='READY' and result['during']['code']==403
          and result['text']['code']==200 and result['text']['ids'] and result['text']['routes']==['OK','OFF'])
    exp,expired,purged=result['expiry'],result['expired'],result['purged']
    check(exp['state']=='READY' and (result['outage'].get('code') in (500,503) or result['outage'].get('dbError'))
          and expired['state']=='EXPIRED' and expired['retained']==0 and expired['commands']==1
          and expired['expires']==exp['expires']<=expired['dbMs']<exp['expires']+600000
          and purged['commands']==0 and purged['state']=='ABSENT' and purged['dbMs']>=exp['expires']+600000)


def verify_case(spec,rows):
    try:
        case=rows[0]['binding']['case']
        events=[r['data'] for r in rows]
        if case=='delete':
            verify_deletion(events)
        else:
            ready,results=events
            check(len(ready)==2 and len({v['postgres'] for v in ready.values()})==2
                  and len({v['redis'] for v in ready.values()})==2)
            if case=='cross-node':
                for mode in ('local','shared'):
                    verify_cycle(ready[mode],results[mode],mode=='shared')
            else:
                check(case=='limits')
                for mode in ('limits','quota'):
                    verify_hosts(ready[mode],1)
                verify_limits(results['limits'])
                raw=results['quota']
                check(raw['count']==512 and raw['inserted']==510 and raw['cleaned']==0 and raw['overflow']==429
                      and sorted(raw['perSubject'])==sorted(raw['scope'])==[200,429])
        return 'PASS','SYNTHETIC_IMAGES_VERIFIED'
    except (ValueError,TypeError,KeyError,IndexError):
        return 'FAIL','IMAGE_EVIDENCE_MISMATCH'


def recovery_step(stage,ctx):
    """13 增量恢复。所有身份由本轮生成，备份后的删除与撤权在任何读请求前重施。"""
    if stage=='cleanup':
        return {}
    check(ctx['phase']=='extended' and stage in ('seed','delta','replay','read'))
    root=Path(ctx['root'])
    state=ctx['state']
    if stage=='seed':
        root.mkdir(mode=0o700,parents=True,exist_ok=True)
        label=owner(ctx['runId'],'images-recovery')
        env,command=build(root,ctx['m2'],label,'Batch2ImageHost')
        manifest=inputs(root,ctx['scope'],ttl=120)
        state.update(env=env,command=command,deleted=str(uuid.uuid4()),revoked=str(uuid.uuid4()),pin=digest(manifest))
    env=dict(state['env'],**ctx['pg'])
    check(env['PGHOST']=='127.0.0.1')
    args=[*state['command'],root,stage,state['deleted'],state['revoked']]
    output=subprocess.run(args,env=env,capture_output=True,text=True,check=True,timeout=90).stdout
    result,=[json.loads(line[6:]) for line in output.splitlines() if line.startswith('STATE ')]
    migration=PROJECT/'recsys-rec-engine/src/main/resources/db/personal-images/V001__temporary.sql'
    refs=dict(migration=hashlib.sha256(migration.read_bytes()).hexdigest(),
              configVersion=hashlib.sha256((root/'posters.json').read_bytes()).hexdigest())
    check(refs['configVersion']==state['pin'])
    def records(actual):
        return [dict(key='41/'+name,fields=dict(command=state[name],**(
            result[name] if actual else dict(commands=1,active=int(stage=='seed'),
                state='READY' if stage=='seed' else 'DELETED',expires=state['expires'][name],
                retained=int(stage=='seed'))))) for name in ('deleted','revoked')]
    if stage=='seed':
        state['expires']={name:result[name]['expires'] for name in ('deleted','revoked')}
        check(records(True)==records(False))
        return dict(expected=records(False),offsets=[],refs=refs)
    if stage in ('delta','replay'):
        check(records(True)==records(False))
        marks={key:digest([state[name],result[name]]) for key,name in [('revocation','revoked'),('deletion','deleted')]}
        if stage=='delta':
            return dict(watermarks=marks,expected=records(False),commits=[
                dict(commitId=state['deleted'],atMs=result['deleteMs']),
                dict(commitId=state['revoked'],atMs=result['revokeMs'])])
        return dict(watermarks=marks,refs=refs)
    return dict(restored=records(True),resumed=[],faults=[])
