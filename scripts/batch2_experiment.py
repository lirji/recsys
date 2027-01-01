"""12 独立重算 SANDBOX 黄金批的请求、用户聚类方差和 A/A、A/B 区间。"""
from collections import defaultdict
from copy import deepcopy
import hashlib
from batch2_recall import maven, remaining_case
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


def stage(snapshot, execution, design, key, expected=400):
    plan = snapshot['plan']
    period = design[key]
    start, end = period['start'], period['end']
    require(plan['source'] == design['source'] == 'SANDBOX' and plan['holesClosed']
            and plan['watermark'] >= end + design['horizon'], '来源或成熟窗错误')
    require(execution['deployment'] == period['deployment'] and execution['effectiveFrom'] <= start
            and end <= execution['effectiveTo'], '版本未覆盖')
    requests = distinct(execution['requests'], lambda r: r['id'])
    require(len(requests) == execution['expectedRequests'] == expected, '请求不完整')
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


SCENARIOS = {
    '12/register': dict(requires=[], fault=None),
    '12/seal': dict(requires=['12/register'], fault=None),
    '12/independent': dict(requires=['12/seal'], fault=None),
    '12/guard': dict(requires=['12/independent'], fault='EXPERIMENT_GUARDS'),
}
BLOCKERS = dict(member='AB_EXECUTION_DRIFT', missing='AB_REQUEST_COUNT', stale='AB_DEPLOYMENT_GAP',
                fallback='AB_FALLBACK', crossed='AB_CONTAMINATION', reused='REUSED_EXPOSURE',
                immature='AB_WINDOW', constant='AB_UNDEFINED_INTERVAL', power='AB_POWER',
                ratio='AB_RATIO_MISMATCH', latency='AB_GUARDRAIL', equivalence='AA_NOT_EQUIVALENT')
GUARDS = [*BLOCKERS,'zero','source','duplicate']


def encode(value):
    return json.dumps(value,sort_keys=True,separators=(',',':'),allow_nan=False).encode()


def sha(value):
    return hashlib.sha256(encode(value)).hexdigest()


def register():
    return dict(schema=1, experiment='trial', approval='approval', scope='test', source='SANDBOX',
                scene='feed', registered=13600000, dataset='a'*64, policy='policy', build='base',
                modelSha='b'*64, fixedLayers='c'*64, preDays=1,horizon=1000,minUsers=20,alpha=.05,power=.8,
                mde=.15,maxFallback=.05,maxContamination=0.,treatmentBps=5000,baselineCtr=.25,designEffect=1.,
                srmAlpha=.01,aaMargin=.12,maxP95Ms=100,maxErrorRate=.02,minCovariates=.8,
                aa=dict(version='v1-aa',start=100000000,end=100010000,deployment='1'*64),
                ab=dict(version='v2-ab',start=100020000,end=100030000,deployment='2'*64))


def sample(design, key):
    period=design[key]
    plan={k:design[k] for k in ('scope','source','scene','build','modelSha','preDays','horizon','minUsers',
                                 'alpha','power','mde','maxFallback','maxContamination')}
    plan.update(version=period['version'],start=period['start'],end=period['end'],
                watermark=period['end']+design['horizon'],holesClosed=True,sourceAccepted=400)
    requests,visible,actions=[],[],[]
    scope=dict(scope=design['scope'],scene=design['scene'],policy=design['policy'])
    for i in range(400):
        user=f'u{i}'
        arm='v1' if i<200 else 'placebo' if key=='aa' else 'onnx'
        model=arm=='onnx'
        fallback=model and i==201
        for pre in (True,False):
            ref=key+('-pre-' if pre else '-live-')+str(i)
            at=period['start']+100+i-(5000 if pre else 0)
            subject=dict(user=user,item='item',traffic='SANDBOX',arm=arm)
            fact=dict(subject,id=ref,at=at,accepted=True,version=period['version'],requested='onnx' if model else 'v1',
                      served='onnx' if model and not fallback else 'rule',reason='not_ready' if fallback else 'ok',
                      artifact=design['modelSha'] if model and not fallback else 'base')
            visible.append(dict(scope,issued=at-5,expires=at+100,qualified=True,fact=fact))
            if i%(3 if pre else 2 if model else 4)==0:
                click=dict(subject,id=ref+'-click',exposure=ref,at=at+1,verified=True)
                actions.append(dict(scope,action='CLICK',version=period['version'],fact=click))
            if not pre:
                requests.append(dict(id=key+str(i),user=user,arm=arm,version=period['version'],
                                     fixedLayers=design['fixedLayers'],member='node',at=at-10,durationMs=5,
                                     success=True,exposures=[ref]))
    # 首次请求失败仍在原分配臂。第二个无展示请求与重复回执分别保留。
    requests.extend([dict(requests[0],id=key+'-fail',at=period['start'],success=False,exposures=[]),
                     dict(requests[1],id=key+'-empty',at=period['start'],exposures=[]),deepcopy(requests[0])])
    visible.append(deepcopy(visible[1]))
    actions.append(deepcopy(actions[1]))
    snapshot=dict(schemaVersion=1,dataset=design['dataset'],approvalRef=design['approval'],policy=design['policy'],
                  plan=plan,visible=visible,actions=actions,order=[],contexts=[])
    execution=dict(observations=sha(snapshot),deployment=period['deployment'],effectiveFrom=period['start'],
                   effectiveTo=period['end'],expectedRequests=402,members=['node'],requests=requests)
    return snapshot,execution


def trial(design,run):
    batch=dict(design=design,trial=dict(schema=1,run=run,design=sha(design),sealed=100040000))
    for key in ('aa','ab'):
        batch[key],batch['trial'][key]=sample(design,key)
    return batch


def inject(batch, name):
    copy=deepcopy(batch)
    d,t,s=copy['design'],copy['trial'],copy['ab']
    e=t['ab']
    requests=e['requests']
    live={v['fact']['id']:v['fact'] for v in s['visible'] if '-live-' in v['fact']['id']}
    if name=='member':
        requests[202]['member']='unknown'
    elif name=='missing':
        requests.pop(400)
    elif name=='stale':
        e['effectiveTo']-=1
    elif name=='fallback':
        for i in range(202,215):
            live['ab-live-'+str(i)].update(served='rule',reason='not_ready',artifact='base')
    elif name=='crossed':
        live['ab-live-201']['user']=requests[201]['user']='u5'
    elif name=='reused':
        live['ab-live-3']['id']=requests[3]['exposures'][0]='aa-live-3'
    elif name=='immature':
        s['plan']['watermark']-=1
    elif name in ('constant','zero'):
        s['actions']=[a for a in s['actions'] if '-pre-' in a['fact']['exposure'] or
                      (name=='zero' and a['fact']['arm']!='v1')]
    elif name=='power':
        d['designEffect']=30
    elif name=='ratio':
        d['treatmentBps']=3000
    elif name=='latency':
        for r in requests[10:35]:
            r['durationMs']=120
    elif name=='equivalence':
        d['aaMargin']=.001
    elif name=='source':
        d['source']='ISOLATED'
    elif name=='duplicate':
        requests[-1]['durationMs']=999
    else:
        raise ValueError('未定义故障')
    t['design']=sha(d)
    e['observations']=sha(s)
    return copy


def independent(snapshot, execution, design, key):
    """再次从原始用户观测推导协变量、聚类方差、功效和请求保护指标。"""
    result=stage(snapshot,execution,design,key,execution['expectedRequests'])
    start=design[key]['start']
    horizon=design['horizon']
    visible={r['fact']['id']:r['fact'] for r in distinct(snapshot['visible'],lambda r:r['fact']['id'])}
    clicked=set()
    for act in distinct(snapshot['actions'],lambda r:r['fact']['id']):
        click=act['fact']
        v=visible[click['exposure']]
        require(act['action']=='CLICK' and click['verified'] and act['version']==v['version']
                and all(click[k]==v[k] for k in ('user','item','arm','traffic'))
                and v['at']<=click['at']<min(v['at']+horizon,snapshot['plan']['watermark']), '点击窗或归属错误')
        clicked.add(v['id'])
    users=defaultdict(lambda:[0,0])
    pre=defaultdict(lambda:[0,0])
    arms={}
    for v in sorted(visible.values(),key=lambda e:(e['at'],e['id'])):
        if start-design['preDays']*86400000<=v['at']<=start-horizon:
            group=pre
        elif v['at']>=start:
            group=users
            arms.setdefault(v['user'],v['arm'])
        else:
            continue
        group[v['user']][0]+=1
        group[v['user']][1]+=int(v['id'] in clicked)
    x={u:y/n for u,(n,y) in pre.items() if u in users}
    avg=sum(x.values())/len(x)
    ratio=sum(y for n,y in users.values())/sum(n for n,y in users.values())
    theta=sum((x[u]-avg)*(users[u][1]-ratio*users[u][0]) for u in x)/sum((v-avg)**2 for v in x.values())
    result.update(theta=theta,unique_visible=sum(n for n,y in users.values()),
                  unique_clicked=sum(y for n,y in users.values()),visible_ctr=ratio)
    requests=distinct(execution['requests'],lambda r:r['id'])
    first={}
    for r in sorted(requests,key=lambda row:(row['at'],row['id'])):
        first.setdefault(r['user'],r['arm'])
    second='onnx' if key=='ab' else 'placebo'
    share=design['treatmentBps']/10000
    norm=NormalDist()
    a=design['baselineCtr']
    b=a+design['mde']
    z=norm.inv_cdf(1-design['alpha']/2)
    total=(z+norm.inv_cdf(design['power']))**2*(a*(1-a)/(1-share)+b*(1-b)/share)*design['designEffect']/design['mde']**2
    result.update(requests=len(requests),request_replays=len(execution['requests'])-len(requests),
                  required_baseline=max(design['minUsers'],math.ceil(total*(1-share))),
                  required_treatment=max(design['minUsers'],math.ceil(total*share)),
                  crossed_assigned_users=len({r['user'] for r in requests if first[r['user']]!=r['arm']}),
                  crossed_users=len({v['user'] for v in visible.values() if v['at']>=start and arms[v['user']]!=v['arm']}))
    result['contamination']=result['crossed_users']/len(arms)
    for label,assignment in [('assigned',first),('visible',arms)]:
        count=len(assignment)
        observed=sum(a==second for a in assignment.values())/count
        result[label+'_users']=count
        result[label+'_treatment_share']=observed
        result[label+'_srm_p']=math.erfc(abs(observed-share)/math.sqrt(2*share*(1-share)/count))
    for arm in ('v1',second):
        group={u:v for u,v in users.items() if arms[u]==arm}
        req=[r for r in requests if r['arm']==arm]
        adjusted=[(n,y-theta*(x.get(u,avg)-avg)) for u,(n,y) in group.items()]
        ctr,rawvar=arm_stats(group.values())
        adj,cupedvar=arm_stats(adjusted)
        n=sum(n for n,y in group.values())
        metrics=dict(users=len(group),exposures=n,clicks=sum(y for n,y in group.values()),ctr=ctr,
                     assigned_users=sum(v==arm for v in first.values()),raw_variance=rawvar,adjusted=adj,
                     cuped_variance=cupedvar,requests=len(req),error_rate=sum(not r['success'] for r in req)/len(req),
                     p95_ms=sorted(r['durationMs'] for r in req)[math.ceil(.95*len(req))-1],
                     coverage=sum(n for u,(n,y) in group.items() if u in x)/n)
        result.update({arm+'_'+metric:value for metric,value in metrics.items()})
    for prefix,field in [('raw','ctr'),('cuped','adjusted')]:
        delta=result[second+'_'+field]-result['v1_'+field]
        variance=result['v1_'+prefix+'_variance']+result[second+'_'+prefix+'_variance']
        margin=z*math.sqrt(variance)
        result.update({prefix+'_'+k:v for k,v in dict(diff=delta,lo=delta-margin,hi=delta+margin,variance=variance,
                      lift=delta/result['v1_'+field],p=math.erfc(abs(delta)/math.sqrt(2*variance))).items()})
    require(key!='aa' or (result['raw_p']>=design['alpha'] and result['raw_lo']>-design['aaMargin']
            and result['raw_hi']<design['aaMargin']), 'A/A 不等效')
    return result


def compare(batch, report):
    design=batch['design']
    t=batch['trial']
    require(report['trial']==sha(t) and report['design']==sha(design)==t['design'] and report['run']==t['run']
            and report['source']=='SANDBOX' and report['status']=='ISOLATED_ONLY'
            and report['conclusion']=='WITHHELD' and report['blockers']==[], '实验边界错误')
    output={}
    for key in ('aa','ab'):
        require(sha(batch[key])==t[key]['observations']==report[key]['observations'], '输入摘要错误')
        output[key]=independent(batch[key],t[key],design,key)
        for metric,expected in output[key].items():
            limit=1e-5 if metric.endswith(('_lo','_hi','_p')) else 1e-9
            require(math.isclose(report[key][metric],expected,abs_tol=limit,rel_tol=0),metric)
    return output


def check_guards(batch, outcomes):
    require(set(outcomes)==set(GUARDS), '缺故障')
    for name,report in outcomes.items():
        require(report['trial']==sha(inject(batch,name)['trial']), '故障对象不符')
        if name in ('source','duplicate'):
            require(report['rejected'] is True and 'conclusion' not in report, '非法输入仍有报告')
            continue
        require(report['conclusion']=='WITHHELD', '自动裁决')
        if name in BLOCKERS:
            require(report['status']=='BLOCKED' and BLOCKERS[name] in report['blockers'], name)
        if name=='immature':
            require(not any(k.startswith(('raw_','cuped_')) for k in report['ab']), '未成熟统计外泄')
        if name=='zero':
            require(report['ab']['raw_lift'] is None and report['ab']['v1_ctr']==0, '零基线错误')


def save(root,batch):
    root.mkdir()
    for name,value in batch.items():
        with (root/(name+'.json')).open('xb') as stream:
            stream.write(encode(value))



def isolated_lineage(source, run_id):
    """独立核对本人来源，不得改写成沙箱。早到点击仍属已接收行为，单列为未归因。"""
    ledger=source['trial']
    require(ledger['run']==run_id and ledger['source']=='ISOLATED','跨批次或错误来源')
    result={}
    used=set()
    for key in ('aa','ab'):
        observation=source[key]
        plan=observation['plan']
        execution=ledger[key]
        require(plan['source']=='ISOLATED' and plan['holesClosed'] and plan['watermark']>=plan['end']+plan['horizon']
                and execution['effectiveFrom']<=plan['start']<plan['end']<=execution['effectiveTo'],'未成熟或缺心跳')
        requests=distinct(execution['requests'],lambda r:r['id'])
        require(len(requests)==execution['expectedRequests']>0,'缺请求')
        owners={}
        for r in requests:
            require(r['version']==plan['version'] and r['member'] in execution['members']
                    and plan['start']<=r['at']<plan['end'] and (r['success'] or not r['exposures']),'版本或成员漂移')
            for ref in r['exposures']:
                require(ref not in used,'曝光重复')
                used.add(ref)
                owners[ref]=r
        visible={}
        for row in distinct(observation['visible'],lambda r:r['fact']['id']):
            v=row['fact']
            require(v['traffic']=='ISOLATED' and row['scope']==plan['scope'] and row['scene']==plan['scene'],'来源漂移')
            if not row['qualified'] or not v['accepted']:
                continue
            owner=owners[v['id']]
            require(all(v[k]==owner[k] for k in ('user','arm','version'))
                    and owner['at']<=row['issued']<=v['at']<min(row['expires'],plan['end'])
                    and v['requested'] and v['served'] and v['artifact'],'无实际服务证据')
            visible[v['id']]=v
        early,clicked=set(),set()
        for row in distinct(observation['actions'],lambda r:r['fact']['id']):
            c=row['fact']
            if row['action']!='CLICK' or not c['verified'] or c['exposure'] not in visible:
                continue
            v=visible[c['exposure']]
            require(row['version']==v['version'] and all(c[k]==v[k] for k in ('user','item','arm','traffic')),
                    '点击归属不符')
            if c['at']<v['at']:
                early.add(c['id'])
            elif c['at']<min(v['at']+plan['horizon'],plan['watermark']):
                clicked.add(v['id'])
        result[key]=dict(requests=len(requests),failed=sum(not r['success'] for r in requests),delivered=len(owners),
                         visible=len(visible),early=len(early),clicks=len(clicked))
    return dict(source='ISOLATED',conclusion='WITHHELD',run=run_id,stages=result)


def run_case(key,root,resources,emit):
    spec=SCENARIOS[key]
    mode=key.split('/')[1]
    if not resources.get('m2') and mode in ('independent','guard'):
        emit('blocked',dict(reason='MAVEN_CACHE_REQUIRED'))
        return
    if mode=='seal':
        sidecar=Path(resources['data'])/'isolated'/resources['runId']
        if not all((sidecar/(n+'.json')).is_file() for n in ('trial','aa','ab')):
            emit('blocked',dict(reason='ISOLATED_LEDGER_REQUIRED'))
            return
    design=register()
    target=sha(design)
    emit('ready',dict(target=target,design=design))
    if mode=='register':
        with (root/'design.json').open('xb') as stream:
            stream.write(encode(design))
        emit('observed',dict(target=target,registered=json.loads((root/'design.json').read_bytes())))
        return
    registered=root.parents[1]/'register'/'1'/'design.json'
    require(registered.read_bytes()==encode(design), '预登记漂移')
    batch=trial(design,resources['runId'])
    if mode=='seal':
        source={n:json.loads((sidecar/(n+'.json')).read_bytes()) for n in ('trial','aa','ab')}
        lineage=isolated_lineage(source,resources['runId'])
        with (root/'lineage-diff.json').open('x') as stream:
            json.dump(lineage,stream)
        save(root/'trial',batch)
        emit('observed',dict(target=target,batch=batch,lineage=lineage,isolated=source))
        return
    sealed=root.parents[1]/'seal'/'1'/'trial'
    require(all((sealed/(k+'.json')).read_bytes()==encode(v) for k,v in batch.items()), '封存输入漂移')
    tests=root/'trials'
    tests.mkdir()
    save(tests/'healthy',batch)
    if spec['fault']:
        for name in GUARDS:
            save(tests/name,inject(batch,name))
        emit('fault',dict(target=target,fault=spec['fault'],effective=True,guards=GUARDS))
    maven(root,resources,'recsys-offline','ExperimentLineageIT',BATCH2_TRIALS=tests)
    reports=json.loads((root/'readouts.json').read_bytes())
    if spec['fault']:
        report=reports.pop('healthy')
        emit('observed',dict(target=target,batch=batch,outcomes=reports))
        emit('disabled',dict(target=target,effective=False,trial=sha(batch['trial'])))
        emit('recovered',dict(target=target,healthy=report['status']=='ISOLATED_ONLY',report=report))
    else:
        report=reports['healthy']
        emit('observed',dict(target=target,batch=batch,report=report))
    with (root/'stats-diff.json').open('x') as out:
        json.dump(compare(batch,report),out,allow_nan=False)


def verify_case(spec,rows):
    try:
        name=rows[0]['binding']['case']
        design=register()
        require('12/'+name in SCENARIOS and rows[0]['data']['design']==design
                and all(r['data']['target']==sha(design) for r in rows), '设计漂移')
        data=next(r['data'] for r in rows if r['stage']=='observed')
        if name=='register':
            require(data['registered']==design, '预登记不符')
        else:
            batch=data['batch']
            require(batch==trial(design,rows[0]['binding']['runId']), '未按封存真值执行')
            if name=='seal':
                require(data['lineage']==isolated_lineage(data['isolated'],rows[0]['binding']['runId']),
                        '旁路读数越界')
            if name=='guard':
                require(rows[1]['data']['guards']==GUARDS and rows[-2]['data']['trial']==sha(batch['trial']), '恢复漂移')
                check_guards(batch,data['outcomes'])
                compare(batch,rows[-1]['data']['report'])
            if name=='independent':
                compare(batch,data['report'])
        return 'PASS','SANDBOX_ONLY_WITHHELD'
    except (ValueError,KeyError,TypeError,IndexError,StopIteration,ZeroDivisionError):
        return 'FAIL','EXPERIMENT_MISMATCH'


if __name__=='__main__':
    print(json.dumps(verify(Path(sys.argv[1])), allow_nan=False))
