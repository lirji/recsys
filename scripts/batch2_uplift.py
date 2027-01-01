"""23 独立机会、按人随机分配及成熟结果。试算输入固定，标签不读取模型或资金。"""
import hashlib
import json
import math
from collections import defaultdict
from pathlib import Path

from batch2_ad_host import launch, marker, remaining_case, require

SCENARIOS={
    '23/scoring':dict(requires=[],fault=None),
    '23/assign':dict(requires=['23/scoring'],fault=None),
    '23/observe':dict(requires=['23/assign'],fault=None),
    '23/estimate':dict(requires=['23/observe'],fault=None),
}


def encode(data):
    return json.dumps(data,separators=(',',':')).encode()


def digest(data):
    return hashlib.sha256(data).hexdigest()


def cohort():
    people=[]
    for i in range(4000):
        subject=digest(encode(['synthetic-opportunity',10000000+i]))
        noise=int(digest(encode(['independent-noise',subject]))[:12],16)%10000
        people.append(dict(subject=subject,noAd=noise<3000,ad=noise<(4500 if i%2 else 3500)))
    return people


def model(root):
    probe=json.loads((root/'probe.json').read_bytes())
    require(probe['scope']=='SYNTHETIC_TEST_ONLY' and probe['publish'] is False)
    for name in ('model_uplift.onnx','uplift_schema.json','synthetic.csv'):
        path=root/name
        require(path.resolve()==path and digest(path.read_bytes())==probe['sha256'][name])
    schema=json.loads((root/'uplift_schema.json').read_bytes())
    require(schema['algorithm']=='tarnet_ipw' and schema['model_version'].startswith('synthetic-')
            and schema['dense_order']==['pctr','pcvr','quality','relevance','log_bid']
            and schema['sparse_order']==['user_id','item_id','ad_id','advertiser_id'])
    return probe['sha256']['model_uplift.onnx']


def run_case(key,root,resources,emit):
    require(key in SCENARIOS)
    try:
        sha=model(Path(resources['data'])/'uplift')
    except (OSError,KeyError,TypeError,ValueError):
        emit('blocked',dict(reason='ISOLATED_UPLIFT_REQUIRED'))
        return
    (root/'potential.json').write_bytes(encode(cohort()))

    def record(stage,data):
        require(data['target']==marker(resources,key))
        if stage=='ready':
            require(data['sha']==sha)
        if 'users' in data:
            users=expand(data)
            (root/'trial-users.json').write_bytes(encode(users))
            (root/'lift.json').write_bytes(encode(data['report']))
            (root/'assignment-diff.json').write_bytes(encode([dict(subject=u['subject'],scorePpm=u['scorePpm'],
                treatment=u['treatment'],validation=u['validation'],operations=u['operations']) for u in users]))
            (root/'control.json').write_bytes(encode([u for u in users if not u['treatment']]))
        emit(stage,data)

    launch(key,root,resources,record,('recsys-ad-serving','recsys-advertiser'),
           'com.recsys.adserving.grpc.Batch2UpliftHost')


def expand(final):
    return [dict(row,operations=row['ids'].split(','),treatmentBps=5000,nowMs=final['now']) for row in final['users']]


def funds(u):
    require(u['opportunities']==3 and u['pending']==0 and u['reserved']==u['charged']+u['released']
            and 0<=u['charged']<=u['visible']<=u['reserved']<=3 and u['costMicros']>=0)
    require((u['charged']==0)==(u['costMicros']==0))
    if u['treatment'] is not True:
        require(u['reserved']==0)


def curve(units,cost):
    # 对每个同分桶只积分一次，横纵坐标统一以整体验证人数归一。
    size=len(units)
    groups=defaultdict(list)
    for score,arm,y in units:
        groups[score].append((2 if arm else -2) if y else 0)
    twice=total=0
    for score in sorted(groups,reverse=True):
        values=groups[score]
        gain=sum(values)
        twice+=(2*total+gain)*len(values)
        total+=gain
    effect=total/size
    area=twice/(2*size**2)
    return effect,area,area-effect/2,(2*cost/total if total>0 else None)


def arithmetic(lift):
    return curve([(score,arm,i<(threshold if arm and lift else 150))
                  for score,threshold in [(500000,300),(-100000,100)]
                  for arm in (False,True) for i in range(400)],80000)


def resamples(n):
    """与 TrialEvaluation 相同的 SplittableRandom 种子与有界整数拒绝抽样。"""
    seed=0x5245535953
    mask=(1<<64)-1
    for _ in range(400):
        indices=[]
        while len(indices)<n:
            seed=(seed+0x9e3779b97f4a7c15)&mask
            z=((seed^(seed>>33))*0x62a9d9ed799705f5)&mask
            r=(((z^(z>>28))*0xcb24d0a5c88c35b3)&mask)>>32
            if n&(n-1)==0:
                indices.append(r&(n-1))
            elif (r>>1)//n*n+n<=1<<31:
                indices.append((r>>1)%n)
        yield indices


def estimates(report,users):
    validation=[u for u in users if u['validation']]
    require(report['validation']==len(validation) and not report['blockers'])
    treated=sum(u['treatment'] for u in validation)
    require(min(treated,len(validation)-treated)>=200 and abs(2*treated-len(validation))<=.1*len(validation))
    for arm in (True,False):
        require(any(u['treatment']==arm and u['result'] for u in validation))
    units=sorted([(u['scorePpm'],u['treatment'],u['result']) for u in validation],key=lambda x:-x[0])
    cost=sum(u['costMicros'] for u in validation)
    require(cost==report['costMicros'] and sum(u['charged'] for u in validation)==report['charged'])
    e=report['estimates']
    actual=curve(units,cost)
    require(math.isclose(e['expectedCostMicros'],2*cost/len(units)))
    require(e['incrementalCostMicros'] is None if actual[-1] is None else math.isclose(e['incrementalCostMicros'],actual[-1]))
    draws=[curve([units[i] for i in sample],0) for sample in resamples(len(units))]
    for j,k in enumerate(('effect','auuc','qini')):
        values=sorted(draw[j] for draw in draws)
        for field,value in zip(('value','lower','upper'),(actual[j],values[9],values[389])):
            require(math.isclose(e[k][field],value,abs_tol=1e-10))


def scoring(final,sha):
    h=final['heads']
    require(0<=h['mu0']<=1 and 0<=h['mu1']<=1 and math.isclose(h['mu1']-h['mu0'],h['delta']))
    for i,name in enumerate(('mu0','mu1')):
        actual=final['probe'][i]
        expected=final['reference'][name]
        require(len(actual)==len(expected)==3 and all(math.isclose(x[0],y[0],abs_tol=1e-6) for x,y in zip(actual,expected)))
    checks=final['checks']
    for mode in ('off','missing','write','mismatch'):
        c=checks[mode]
        require(c['state']=='ORGANIC' and c['reason']=='UNKNOWN' and c['people']==c['funds']==c['activity']==c['sponsored']==0)
        require(c['score'] is None if mode in ('off','missing') else c['model']==sha)
    valid=checks['valid']
    require(valid['people']==1 and valid['model']==sha and valid['score']==math.floor(h['delta']*1000000+.5))
    require((valid['reason'],valid['funds'],valid['sponsored']) in [('CONTROL',0,0),('SPONSORED',1,1)])


def check_users(key,ready,final,people):
    n=32 if key=='23/observe' else 4000
    users=expand(final)
    expected={p['subject']:p for p in people[:n]}
    require([u['subject'] for u in users]==sorted(expected))
    require(len({op for u in users for op in u['operations']})==3*n)
    require(final['pre']['missing']==n and 'MISSING_OUTCOME' in final['pre']['blockers'] and final['pre']['estimates'] is None)
    report=final['report']
    require(report['trial']==ready['trial'] and report['modelSha']==ready['sha'] and report['enrolled']==n)
    for u in users:
        person=expected[u['subject']]
        for purpose,field in [('assignment','treatment'),('validation','validation')]:
            token=encode(['ad-trial-v1',purpose,ready['scope'],ready['trial'],ready['salt'],u['subject']])
            require(u[field] is (int(digest(token)[:12],16)%10000<5000))
        require(len(u['operations'])==3 and all(u['operations']) and abs(u['scorePpm'])<=1000000
                and u['low']==u['scorePpm']==u['high'])
        require(u['firstMs']<ready['end'] and u['matureMs']==u['firstMs']+30000)
        funds(u)
        require(u['sponsored']==u['qualifications']==u['reserved']==u['charged']==(3 if u['treatment'] else 0)
                and u['paid']==u['costMicros'])
        if key=='23/assign':
            require(u['result'] is None)
            continue
        require(u['source']=='independent' and u['matureMs']<=u['watermarkMs']<=u['nowMs'])
        require(u['result'] is person['ad' if u['treatment'] else 'noAd'])
        require(u['firstMs']<=u['occurredMs']<u['matureMs'] if u['result'] else u['occurredMs'] is None)
    if key!='23/assign':
        a,b,c,d,e=final['negative']
        require(a==403 and d==204 and all(400<=status<500 for status in (b,c,e)) and report['missing']==0)
    if key=='23/estimate':
        require(final['now']>=ready['end'] and arithmetic(True)==(.125,.125,.0625,800)
                and arithmetic(False)==(0.,0.,0.,None))
        estimates(report,users)


def verify_case(spec,rows):
    try:
        binding=rows[0]['binding']
        key='23/'+binding['case']
        require(binding['item']=='23' and SCENARIOS[key]=={k:spec[k] for k in ('requires','fault')})
        ready,final=[row['data'] for row in rows]
        require(ready['target']==final['target']==marker(binding,key) and final['legacy']==0)
        people=cohort()
        require(ready['input']==digest(encode(people)))
        if key=='23/scoring':
            scoring(final,ready['sha'])
        else:
            check_users(key,ready,final,people)
        return 'PASS','ISOLATED_TRIAL_VERIFIED'
    except (ValueError,IndexError,KeyError,TypeError,AttributeError,ArithmeticError):
        return 'FAIL','ISOLATED_TRIAL_DIFFERENCE'


def recovery_entry(fields):
    """13 扩展按试验号保存首分、分组和独立结果，保留原始布尔值。"""
    row={k:fields[k] for k in ('trial','score','treatment','validation','result')}
    require(row['trial'] and type(row['score']) is int and abs(row['score'])<=1000000
            and all(type(row[k]) is bool for k in ('treatment','validation','result')))
    return dict(key='23/'+row['trial'],fields=row)
