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



def capture_personal(lab, data):
    """仅供 15 可见点击场景调用，关闭浏览器流量后再用同一隔离实例的数据库时钟封窗。"""
    import time

    def query(sql, statement):
        # json_agg 的内嵌换行不代表 psql 换行分隔的下一条记录。统一为 jsonb 后按完整对象解码。
        raw = sql('SELECT to_jsonb(t) FROM (' + statement + ') t').strip()
        decoder = json.JSONDecoder()
        rows, offset = [], 0
        while offset < len(raw):
            row, offset = decoder.raw_decode(raw, offset)
            require(isinstance(row, dict), '本人采集结果不是对象')
            rows.append(row)
            if offset < len(raw):
                require(raw[offset] in '\r\n', '本人采集结果行分隔错误')
                while offset < len(raw) and raw[offset] in '\r\n':
                    offset += 1
        return rows

    deliveries = query(lab.sql, """
        SELECT d.operation_id,d.delivery_id,d.scope,d.scene,d.experiment_version,d.user_id,d.bucket,
               d.requested,d.served,d.reason,d.artifact,d.state,d.slots,d.issued_ms,d.expires_ms,
               floor(extract(epoch from d.created_at)*1000)::bigint AS created,
               d.policy_version,p.traffic,p.approval,p.active,p.revoked,p.ratio,p.duration_ms,
               s.exposure_id,s.item_id,s.position,s.receipt_ref
        FROM personal_delivery_v1.delivery d
        JOIN personal_delivery_v1.policy p ON (p.scope,p.source,p.version)=(d.scope,d.source,d.policy_version)
        LEFT JOIN personal_delivery_v1.delivery_snapshot s ON (s.scope,s.delivery_id)=(d.scope,d.delivery_id)
        ORDER BY d.created_at,s.position""")
    receipts = data['fact']['receipt']
    if not deliveries or not receipts or any(not d['issued_ms'] or not d['artifact'] for d in deliveries):
        return dict(blocked='ISOLATED_EXECUTION_REQUIRED')
    if any(d['approval']!='ISOLATED' or d['traffic']!='ISOLATED' or not d['active'] or d['revoked']
           for d in deliveries):
        return dict(blocked='ISOLATED_APPROVAL_REQUIRED')
    end = max(max(d['issued_ms'] for d in deliveries), max(r['accepted_ms'] for r in receipts)) + 1
    horizon = register()['horizon']
    deadline = time.monotonic()+20
    while True:
        state, = query(lab.behavior, """
            SELECT floor(extract(epoch from clock_timestamp())*1000)::bigint AS watermark,
                (SELECT count(*) FROM personal_receipt_v1.fact) AS facts,
                (SELECT count(*) FROM personal_receipt_v1.fact WHERE accepted_ms IS NULL) AS waiting,
                (SELECT count(*) FROM personal_receipt_v1.outbox WHERE state<>'PUBLISHED') AS pending,
                (SELECT count(*) FROM behavior_event_outbox WHERE status<>'PUBLISHED') AS unsent""")
        # 单次数据库快照读取成员、锚点与实际区间，避免查询之间刚好追加心跳。
        snapshot, = query(lab.sql, """
            SELECT (SELECT json_agg(t) FROM (SELECT version,from_ms,to_ms FROM experiment_effective_v1
                        WHERE scope='local48') t) AS windows,
                   (SELECT json_agg(t) FROM (SELECT members,from_ms,to_ms,max_gap_ms FROM experiment_membership
                        WHERE scope='local48') t) AS members,
                   (SELECT json_agg(t) FROM (SELECT instance,boot,version,at_ms FROM experiment_applied
                        WHERE scope='local48' ORDER BY at_ms) t) AS anchors""")
        windows = snapshot['windows'] or []
        if state['watermark'] >= end+horizon and any(w['to_ms']>=end for w in windows):
            break
        if time.monotonic() >= deadline:
            return dict(blocked='ISOLATED_MATURITY_REQUIRED')
        time.sleep(.25)
    actual = query(lab.behavior, """
        SELECT exposure_id,operation_id,delivery_id,user_id,item_id,experiment_version,bucket,requested,served,
               reason,artifact,receipt_ref,traffic,scope,scene,position,policy_version,issued_ms,expires_ms
        FROM personal_receipt_v1.exposure""")
    return dict(run=lab.run_id,target=data['target'],version=data['version'],members=snapshot['members'],anchors=snapshot['anchors'],
                windows=windows,clock=state,horizon=horizon,delivery=deliveries,receipt=receipts,exposure=actual,
                pages=browser_pages(data))


def browser_pages(data):
    return [dict(operation_id=p['operationId'],delivery_id=p['deliveryId'],
                 exposures=[i['exposureId'] for i in p['items']]) for p in (data['ui']['view'],data['later'])]


def personal_trial(proof, run):
    """只有一个真实只读版本，两次翻页合为一次旁路核对，绝不标成 A/A 和 A/B。"""
    from batch2_versions import overlap
    require(proof['run']==run and proof['target'] and proof['version'], '跨批或缺少实际版本')
    membership, = proof['members']
    members = membership['members']
    require(members==['a'] and membership['max_gap_ms']==15000, '本人接流成员不符')
    windows = overlap(proof['anchors'],membership['from_ms'],membership['to_ms'],members,15000)
    require(len({row['boot'] for row in proof['anchors']})==1 and all(row['instance']=='a' and row['version']==proof['version']
            for row in proof['anchors']), '接流启动号、成员或版本变化')
    require(windows==sorted(proof['windows'],key=lambda w:w['from_ms']), '接流时间线漂移')
    requests, owners = {}, {}
    fields = ('operation_id','delivery_id','scope','scene','user_id','experiment_version','bucket',
              'requested','served','reason','artifact','issued_ms','expires_ms','policy_version','traffic')
    for row in proof['delivery']:
        require(row['approval']==row['traffic']=='ISOLATED' and row['active'] is True and row['revoked'] is False
                and row['scope']=='local48' and row['scene']=='FEED' and row['policy_version']=='natural-text-v1'
                and row['ratio']==5000 and row['duration_ms']==1000 and row['state']=='COMPLETE'
                and row['experiment_version']==proof['version'] and row['artifact'] and row['bucket']
                and row['requested'] and row['served'] and row['reason']
                and row['created']<=row['issued_ms']<row['expires_ms'], '签发授权、版本或执行证据缺失')
        op, ref = row['operation_id'], row['exposure_id']
        req = requests.setdefault(op,dict(id=op,at=row['created'],member=members[0],version=row['experiment_version'],
                                 user=row['user_id'],arm=row['bucket'],success=True,exposures=[]))
        require(ref and ref not in owners and row['position']==len(req['exposures'])+1,'曝光重复或错位')
        if req['exposures']:
            first=owners[req['exposures'][0]]
            require(all(first[k]==row[k] for k in (*fields,'slots','created')), '单次请求被拆分')
        req['exposures'].append(ref)
        owners[ref]=row
    pages=proof['pages']
    require(len(requests)==len(pages)==len({p['delivery_id'] for p in pages})==2
            and set(requests)=={p['operation_id'] for p in pages}, '缺失真实请求')
    for p in pages:
        refs=requests[p['operation_id']]['exposures']
        require(refs==p['exposures'] and owners[refs[0]]['delivery_id']==p['delivery_id']
                and len(refs)==owners[refs[0]]['slots'], '浏览器与签发不一致')
    visible, actions = [], []
    exposure, = proof['exposure']
    owner=owners[exposure['exposure_id']]
    require(owner['exposure_id']==pages[0]['exposures'][0]
            and all(exposure[k]==owner[k] for k in (*fields,'item_id','position','receipt_ref')), '行为侧资格错配')
    require(sorted(c['kind'] for c in proof['receipt'])==['CLICK','VISIBLE'], '缺失点击或可见')
    for row in proof['receipt']:
        require(row['accepted_ms']>=row['observed_ms'] and row['event_id'] and not row['rejection']
                and all(row[k]==owner[k] for k in ('operation_id','delivery_id','exposure_id','item_id','user_id',
                        'scope','scene','experiment_version','position','bucket','traffic','receipt_ref')), '回执归属不符')
        common=dict(user=row['user_id'],arm=row['bucket'],item=row['item_id'],traffic=row['traffic'],at=row['observed_ms'])
        if row['kind']=='VISIBLE':
            require(row['visible_state']=='PUBLISHED' and row['visible'] and row['focused']
                    and row['ratio']>=owner['ratio'] and row['duration_ms']>=owner['duration_ms'], '不合格可见')
            visible.append(dict(scope=owner['scope'],scene=owner['scene'],issued=owner['issued_ms'],
                expires=owner['expires_ms'],qualified=True,fact=dict(common,id=row['exposure_id'],version=proof['version'],
                accepted=True,requested=owner['requested'],served=owner['served'],artifact=owner['artifact'])))
        else:
            require(row['status']=='PUBLISHED' and row['action']=='CLICK' and row['behavior_id'], '未完成点击')
            actions.append(dict(version=proof['version'],action='CLICK',fact=dict(common,
                id=row['event_id'],exposure=row['exposure_id'],verified=True)))
    start=min(r['at'] for r in requests.values())
    end=max(max(d['issued_ms'] for d in owners.values()),max(c['accepted_ms'] for c in proof['receipt']))+1
    window, = [w for w in windows if w['version']==proof['version'] and w['from_ms']<=start<end<=w['to_ms']]
    clock=proof['clock']
    require(clock['facts']==len(proof['receipt']) and clock['waiting']==clock['pending']==clock['unsent']==0
            and proof['horizon']==register()['horizon'] and clock['watermark']>=end+proof['horizon'], '缺口或未成熟')
    plan=dict(source='ISOLATED',scope=owner['scope'],scene=owner['scene'],version=proof['version'],start=start,end=end,
              horizon=proof['horizon'],watermark=clock['watermark'],holesClosed=True)
    execution=dict(requests=list(requests.values()),members=members,expectedRequests=len(pages),
                   effectiveFrom=window['from_ms'],effectiveTo=window['to_ms'])
    return dict(trial=dict(run=run,source='ISOLATED',personal=execution),
                personal=dict(plan=plan,visible=visible,actions=actions))


def isolated_lineage(source, run_id):
    """独立核对本人来源，不得改写成沙箱。早到点击仍属已接收行为，单列为未归因。"""
    ledger=source['trial']
    require(ledger['run']==run_id and ledger['source']=='ISOLATED','跨批次或错误来源')
    result={}
    used=set()
    for key in (('personal',) if 'personal' in ledger else ('aa','ab')):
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


def approved_source(resources):
    """只接受启动时冻结的单个 15 封存号及摘要，禁止扫描目录拼接多批。"""
    from uuid import UUID
    import re
    pin=resources.get('personalSource')
    if not pin:
        return None
    require(set(pin)=={'runId','summary'} and str(UUID(pin['runId']))==pin['runId']
            and pin['runId']!=resources['runId'] and re.fullmatch('[0-9a-f]{64}',pin['summary']),
            '来源封存号错误')
    return pin


def archived_proof(source, pin):
    def digest_text(text):
        return hashlib.sha256(text.encode()).hexdigest()
    summary=json.loads(source['summary'])
    result=json.loads(source['result'])
    run=pin['runId']
    key='15/visible-click'
    require(source['closed']==pin and digest_text(source['summary'])==pin['summary']
            and summary['runId']==result['runId']==run and summary['revision']==result['revision']
            and summary['scenarios'][key]==result['status']=='PASS' and result['exitCode']==0
            and result['item']=='15' and result['case']=='visible-click' and result['attempt']==1
            and digest_text(source['result'])==summary['attempts'][key]['sha256']
            and digest_text(source['events'])==result['eventsSha256'], '封存链或本人场景不符')
    events=[json.loads(line) for line in source['events'].splitlines()]
    require([e['stage'] for e in events]==['begin','ready','observed','closed']
            and events[-1]['data']=={'pending':[]},'未关闭本人场景')
    bound={k:result[k] for k in ('attempt','runId','scope','revision','item','case','inputSha256','resourceSha256')}
    require(all(e['binding']==bound and e['seq']==n for n,e in enumerate(events,1)), '本人事件跨批')
    ready=events[1]['data']
    flow=events[2]['data']
    proof=flow.get('lineage')
    if not proof or proof.get('blocked'):
        return proof
    require(proof['target']==flow['target']==ready['target'] and proof['version']==flow['version']==ready['version']
            and proof['receipt']==flow['fact']['receipt'] and proof['run']==run
            and proof['pages']==browser_pages(flow),'旁路来源漂移')
    return proof


def personal_input(root, pin):
    folder=root.parents[3]/pin['runId']
    def read(path):
        require(path==path.resolve() and path.is_file() and path.stat().st_size<=1_500_000,'输入越界')
        return path.read_bytes().decode()
    prior=folder/'15'/'visible-click'/'1'
    return dict(closed=json.loads(read(folder/'closed.json')),summary=read(folder/'summary.json'),
                result=read(prior/'result.json'),events=read(prior/'events.jsonl'))


def run_case(key,root,resources,emit):
    spec=SCENARIOS[key]
    mode=key.split('/')[1]
    if not resources.get('m2') and mode in ('independent','guard'):
        emit('blocked',dict(reason='MAVEN_CACHE_REQUIRED'))
        return
    pin=approved_source(resources)
    if mode=='seal':
        archive=personal_input(root,pin) if pin else None
        proof=archived_proof(archive,pin) if archive else None
        if not proof or proof.get('blocked'):
            reason=(proof or {}).get('blocked','ISOLATED_LEDGER_REQUIRED')
            require(reason in {'ISOLATED_LEDGER_REQUIRED','ISOLATED_APPROVAL_REQUIRED','ISOLATED_EXECUTION_REQUIRED',
                               'ISOLATED_MATURITY_REQUIRED'}, '来源阻断码异常')
            emit('blocked',dict(reason=reason))
            return
    design=register()
    target=sha(design)
    emit('ready',dict(target=target,design=design,personalSource=pin))
    if mode=='register':
        with (root/'design.json').open('xb') as stream:
            stream.write(encode(design))
        emit('observed',dict(target=target,registered=json.loads((root/'design.json').read_bytes())))
        return
    registered=root.parents[1]/'register'/'1'/'design.json'
    require(registered.read_bytes()==encode(design), '预登记漂移')
    batch=trial(design,resources['runId'])
    if mode=='seal':
        source=personal_trial(proof,pin['runId'])
        save(root/'isolated',source)
        lineage=isolated_lineage(source,pin['runId'])
        with (root/'lineage-diff.json').open('x') as stream:
            json.dump(lineage,stream)
        save(root/'trial',batch)
        emit('observed',dict(target=target,batch=batch,lineage=lineage,isolated=archive))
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
                pin=approved_source(dict(runId=rows[0]['binding']['runId'],personalSource=rows[0]['data']['personalSource']))
                run=pin['runId']
                proof=archived_proof(data['isolated'],pin)
                require(data['lineage']==isolated_lineage(personal_trial(proof,run),run),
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
