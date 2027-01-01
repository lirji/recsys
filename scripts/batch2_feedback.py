"""07 独立核对两种来源的原号、缓存命中、首个新交付及投影延迟。"""
from pathlib import Path
import json
from batch2_windows import label, compile_host, execute, require, remaining_case

SCENARIOS = {
    '07/fresh-page': dict(requires=[], fault=None),
    '07/late-fill': dict(requires=['07/fresh-page'], fault='late-writer'),
    '07/unknown': dict(requires=['07/fresh-page'], fault='source-unavailable'),
    '07/delay': dict(requires=['07/fresh-page'], fault=None),
}


def latency(records):
    report = dict(total=len(records), timeout=0, visibleAtAck=0, lowerNs=[], acceptedNs=[], projectionNs=[],
                  nextPageNs=[], totalNs=[], resolutionNs=[],commitNs=[])
    for row in records:
        start, accept, readable, page = row['t']
        require(0 <= start <= accept, '受理时钟错序')
        report['acceptedNs'].append(accept-start)
        if 'sample' in row:
            lower,upper,polls=row['sample']
            commit_lower,commit,commit_polls=row['commit']
            require(start<=lower<=row['deadline'] and polls>=1 and start<=commit_lower<=row['deadline']
                    and commit_polls>=1,'缺失独立观察区间')
            if commit==-1:
                require(readable is None,'已投影却无提交观察')
            else:
                require(commit_lower<=commit<=row['deadline'],'提交超出观察区间')
                report['commitNs'].append(commit-start)
            if readable is not None:
                require(lower<=upper==readable<=row['deadline'],'首次可读超出采样边界')
                report['resolutionNs'].append(upper-lower)
            else:
                require(upper==-1,'截止前已有读数')
        if page is None:
            require(readable is None and row['deadline']>=accept, '截止早于受理或漏记后继页')
            report['timeout']+=1
            report['lowerNs'].append(row['deadline']-start)
            continue
        require(readable is not None and start<=readable<=page and page>=accept,'可读或翻页时钟无效')
        report['visibleAtAck']+=int(readable<=accept)
        report['projectionNs'].append(max(0,readable-accept))
        report['nextPageNs'].append(page-max(readable,accept))
        report['totalNs'].append(page-start)
    return report


def boundary(phase,ttl,remaining):
    if phase=='bypass':
        require(ttl==remaining==-2,'关闭缓存仍读到旧键')
    else:
        require(ttl>0 and {'hit':remaining==ttl,'middle':0<=ttl/2-remaining<120,
                           'edge':0<remaining<=90,'expired':remaining==-2}.get(phase,False),'未到达指定剩余 TTL')
    return True


def probes(row,phase):
    # 仅动作前的越窗样本可重采。保留原页复核，最终读仍须独立通过原边界。
    boundary(phase,row['ttl'],row['remaining'])
    missed=row.get('missed',[])
    require(len(missed)<=2,'TTL 重采超限')
    pages=[]
    for miss,following in zip(missed,missed[1:]+[row]):
        ttl,remaining=miss['ttl'],miss['remaining']
        require(ttl>0 and miss['expired']==-2 and (remaining==-2 or remaining>=0) and
                ((phase=='edge' and remaining<=0) or
                 (phase=='middle' and (remaining==-2 or ttl/2-remaining>=120))),'重采原因不符')
        a,b=miss['first'],miss['second']
        require(all(a[k]==b[k]==row['first'][k] for k in ('pid','generation','cache'))
                and b['hits']==a['hits']+1 and b['calls']==a['calls'],'重采前缓存或代次错误')
        fresh=following['first']
        require(fresh['calls']>b['calls'] and fresh['hits']==b['hits'],'过期后没有真实重读')
        pages.append((a,b))
    return pages


def validate_matrix(records,issued):
    phases={'strict':('hit','middle','edge','expired'),'candidate':('hit','middle','edge','expired'),'disabled':('bypass',)}
    cases=[(mode,phase,action) for mode in phases for phase in phases[mode]
           for action in ('click','duplicate','impression','all')]
    require(len(records)==len(cases),'TTL 矩阵不完整')
    for i,(row,case) in enumerate(zip(records,cases)):
        mode,phase,action=case
        require((row['profile'],row['phase'],row['action'])==case,'边界用例错位')
        missed=probes(row,phase)
        first,second,later,again=(row[k] for k in ('first','second','later','again'))
        require(first['pid']==second['pid']==again['pid']!=later['pid'],'未跨实例读取')
        require(second['hits']-first['hits']==int(mode!='disabled') and
                second['calls']-first['calls']==int(mode=='disabled'),'二次读取策略错误')
        require(first['generation']==second['generation'] and
                later['generation']==again['generation']==first['generation']+{'click':1,'all':4}.get(action,0),
                '反馈代错误')
        if action=='duplicate':
            require(row['retry']=='DUPLICATE' and row['old']['generation']+1==first['generation'],'重投不幂等')
        slots=('first','second','later','again')+(('old',) if action=='duplicate' else ())
        pages=[(slot,row[slot]) for slot in slots]
        pages.extend(('missed',page) for pair in missed for page in pair)
        for slot,page in pages:
            replaced=(action=='duplicate' and slot!='old') or (action=='click' and slot in ('later','again'))
            ids=set(page['exposures'])
            require(page['user']==830001+i and page['status']==200 and page['items']==([2,3,4] if replaced else [1,2,3])
                    and len(ids)==3 and all(ids) and not ids.intersection(issued),'物品、身份或曝光号错误')
            issued.update(ids)
            require(page['cache'] is None if mode=='disabled' else page['cache'].startswith(
                    'cache:recommend:'+('v3:' if mode=='strict' else 'v2:')),'缓存或命名空间串用')
    return len(records)


def bypassed(row):
    require(row['status']==200 and row['unknown']>0 and row['writes']==0,'未知状态漏报或写回缓存')


def validate(mode, evidence):
    if mode=='late-fill':
        ids=evidence['A']+evidence['B']
        require(len(evidence['A'])==len(evidence['B'])==132 and len(set(ids))==264
                and all(ids) and evidence['next']==5 and evidence['ACalls']<=3 and evidence['BCalls']<=3,
                '迟写污染、重复交付或回源超额')
        rows=evidence['attempts']
        require([r['record_offset'] for r in rows]==list(range(5))
                and all(r['partition_id']==0 for r in rows)
                and [r['status'] for r in rows]==['APPLIED']*3+['NO_EFFECT','APPLIED'],'反馈重放不符')
        after=evidence.get('after')
        require(after and after['turns']==40 and len(after['A'])==len(after['B'])==84
                and 1<=after['ACalls']<=2 and 1<=after['BCalls']<=2,'缺最终复核后迟写证据')
        ids+=after['A']+after['B']
        require(all(ids) and len(set(ids))==432,'复核前后曝光串用')
        expected=[dict(generation=0,refs=0,facts=0,outbox=0,rejected=1)]
        expected.extend(dict(generation=g,refs=m,facts=m,outbox=1) for g,m in ((1,1),(1,2),(1,1),(2,0)))
        require(evidence['revisions']==expected,'发件故障未命中、回滚、双击或反向删除升代错误')
        return dict(exposures=len(ids),applied=4)
    require(set(evidence)=={'db','replica'},'缺少来源')
    issued=set()
    result={}
    for source,rows in evidence.items():
        require(len(rows)==(101 if mode=='delay' else 2),'样本不全')
        offsets=[0,0]
        unresolved=0
        for n,r in enumerate(rows):
            if mode=='delay':
                require(r['sample'] and r['commit'] and r['outbox']['captured_ms']>0
                        and r['t'][1]<=r['publish'] and r['accepted']=='INSERTED','缺独立时钟或受理证据')
                if r['t'][2] is None:
                    require(r['t'][3] is None and 'later' not in r,'超时后仍有交付')
                    unresolved+=1
                    continue
            first,second,later,again=(r[k] for k in ('first','second','later','again'))
            for index,page in enumerate((first,second,later,again)):
                require(page['status']==200 and page['user']==810000+n
                        and page['items']==([1,2,3] if index<2 else [2,3,4]),'首个新交付不符')
                ids=set(page['exposures'])
                require(len(ids)==3 and all(ids) and not ids.intersection(issued),'曝光复用')
                issued.update(ids)
            require(first['pid']==second['pid']!=again['pid'] and later['pid']==(first if n%2==0 else again)['pid']
                    and second['hits']==first['hits']+1 and second['calls']==first['calls']
                    and first['generation']==second['generation']==later['generation']-1==again['generation']-1,
                    '进程、代次或缓存不符')
            require(r['accepted']=='INSERTED' and r['duplicate']=='DUPLICATE' and r['t'][1]<=r['publish']<=r['t'][3],
                    '提交或原号重放失败')
            if source=='replica':
                p=r['projection']
                part=p['partition_id']
                require(part in (0,1) and p['record_offset']==r['next']-1
                        and p['sha']==r['outbox']['wire_payload_sha256'] and p['status']=='APPLIED'
                        and r['outbox']['status']=='PUBLISHED','发件与位点不一致')
                gap=p['record_offset']-offsets[part]
                require(0<=gap<=unresolved,'无法由超时样本解释的位点跳跃')
                unresolved-=gap
                offsets[part]=r['next']
            if mode=='unknown':
                bypassed(r['compat'])
                require(all(p['unknown']>0 and p['writes']==0 for p in r['bad'])
                        and [p['status'] for p in r['bad']]==[503,503] and [p['items'] for p in r['recovered']]==[[2,3,4]]*2,
                        '未知当空集或恢复缺失')
        result[source]=dict(cold=latency(rows[:1]),warm=latency(rows[1:]),next=offsets,
                            same=(len(rows)-1)//2,cross=len(rows)//2)
        if mode=='delay':
            result[source].update(same=latency(rows[2::2]),cross=latency(rows[1::2]))
        if mode=='unknown' and source=='replica':
            recovery=rows[-1]['loss']
            for key in ('missingSet','missingMetadata'):
                require(len(recovery[key])==2 and all(p['status']==503 and p['unknown']>0 and p['writes']==0
                        for p in recovery[key]),'副本缺损仍可读')
            require(recovery['positions']==[r['next'],r['next']+1] and recovery['members']==['1','21']
                    and recovery['generation']==1,'副本重放未追平')
            require(rows[-1]['pressure']==['FeedbackCacheProbe.run','boundsWaitersAndDoesNotShareDeliveryIds',
                    'leaderFailureReleasesAllSlots','invalidationStormLeavesRoomForColdUsers'],'缺占位与等待断言')
        if mode=='fresh-page':
            result[source]['boundaries']=validate_matrix(rows[-1]['matrix'],issued)
            misses=sum(len(sample.get('missed',[])) for sample in rows[-1]['matrix'])
            if misses:
                result[source]['missedWindows']=misses
    return result


def run_case(key,root,resources,emit):
    spec=SCENARIOS[key]
    mode=key.split('/')[1]
    target=label(resources['runId'],key)
    emit('ready',dict(mode=mode,target=target))
    env,java=compile_host(root,resources,['recsys-rec-engine','recsys-behavior'],'Batch2FeedbackHost',target)
    evidence={}
    for source in (['race'] if mode=='late-fill' else ['db','replica']):
        folder=root/source
        folder.mkdir()
        execute([*java,'-Dapi.version=1.40','com.recsys.recengine.filter.seen.Batch2FeedbackHost',
                 str(folder),mode if source=='race' else mode+':'+source], folder/'host.log',600,env)
        evidence.update(json.loads((folder/'observed.json').read_bytes()))
    summary=validate(mode,evidence)
    if spec['fault']:
        trigger=evidence['attempts'] if mode=='late-fill' else [r['bad'] for rows in evidence.values() for r in rows]
        emit('fault',dict(target=target,fault=spec['fault'],effective=bool(trigger),trigger=trigger))
    emit('observed',dict(target=target,evidence=evidence,summary=summary))
    if spec['fault']:
        emit('disabled',dict(target=target,effective=False))
        recovery=evidence['next'] if mode=='late-fill' else [r['recovered'] for rows in evidence.values() for r in rows]
        emit('recovered',dict(target=target,healthy=bool(recovery),observations=recovery))
    (root/('feedback-latency.json' if mode=='delay' else 'pages.json')).write_text(json.dumps(summary))


def verify_case(spec,rows):
    start=rows[0]['data']
    mode=start['mode']
    binding=rows[0]['binding']
    require(mode==binding['case'] and start['target']==label(binding['runId'],'07/'+mode), '批次不符')
    data=rows[2 if spec['fault'] else 1]['data']
    evidence=data['evidence']
    require(data['summary']==validate(mode,evidence),'复算不符')
    if spec['fault']:
        require(rows[-1]['data']['observations']==(evidence['next'] if mode=='late-fill' else
                [r['recovered'] for k in ('db','replica') for r in evidence[k]]),'恢复证据不符')
    return ('MEASURED','NO_Q2_THRESHOLD') if mode=='delay' else ('PASS','FEEDBACK_VERIFIED')


def recovery_step(stage, ctx):
    """13 重建已投影但遗失的集合，再按旧位点消费尚未确认的事件。"""
    from batch2_windows import joint_step, stream_result
    raw = joint_step(stage, ctx, 'seen', ['recsys-rec-engine','recsys-behavior'],
                     'com.recsys.recengine.filter.seen.Batch2FeedbackHost')
    if stage == 'cleanup':
        return {}
    members = ['1'] if stage == 'seed' else ['1','2']
    return stream_result(stage,ctx,raw,dict(members=members,generation=len(members),applied=len(members)))
