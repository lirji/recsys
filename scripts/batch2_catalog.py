"""17 双分片目录。按物理读数、API 回执与事件逐个复算。"""
import json
import uuid
from collections import defaultdict

from batch2_ad_host import launch, marker, remaining_case, require

SCENARIOS = {
    '17/topology': dict(requires=[], fault=None),
    '17/owner': dict(requires=['17/topology'], fault=None),
    '17/fanout': dict(requires=['17/owner'], fault='SHARD_OFFLINE'),
}


def run_case(key, root, resources, emit):
    require(key in SCENARIOS)

    def observe(stage, data):
        require(data['target'] == marker(resources, key))
        if 'diff' in data:
            (root/'catalog-diff.json').write_text(json.dumps(data['diff'], indent=2))
        emit(stage, data)

    launch(key, root, resources, observe, ('recsys-advertiser','recsys-ad-serving'),
           'com.recsys.advertiser.catalog.Batch2CatalogHost')


def shards(ready):
    zero, one = ready['shards']
    require(zero['system'] != one['system'])
    for index, db in enumerate(ready['shards']):
        require(db['system'].isdigit() and db['shard_id']==index and db['mode']=='ACTIVE'
                and db['source_id']==ready['source'] and db['initialization_ready'] is True
                and db['topology_version']=='advertiser-mod2-child-ad-mod2-v1'
                and db['topic_name']=='ad-catalog-v1'
                and json.loads(db['writers'])=={'init-test':7,'http-a':8,'http-b':9})
        require(db['resources']==zero['resources']==db['checksums'] and len(set(db['checksums']))==3
                and all(len(h)==64 and int(h,16)>0 for h in db['checksums']))
        for name in ('cluster_id','topic_id'):
            require(db[name] and db[name]==zero[name])


def events(data, expected):
    """同一广告从版本一连续递增，最终物化摘要和墓碑不得倒退。"""
    diff = data['diff']
    require(data['quarantine']==0 and len(diff)==sum(expected.values()))
    require(len(set(e['broker_offset'] for e in diff))==len(diff))
    seen = defaultdict(list)
    for event in diff:
        ad = event['ad_id']
        version = event['aggregate_version']
        seen[ad].append(version)
        require(event['event_id']==f"{data['source']}:ad:{ad}:{version}"
                and event['state']=='PUBLISHED' and event['broker_offset']>=0
                and event['fence']>=1 and event['attempts']>=1
                and event['version']==expected[ad] and event['shard_id']==(1 if ad in (102,303) else 0))
        if version==expected[ad]:
            require(event['digest']==event['payload_sha256'] and len(event['digest'])==64
                    and int(event['redis'].split(':')[1])==version)
            owner = {102:1,103:2,104:2,303:3}[ad]
            removed = ad==303 and version==3
            require(event['deleted'] is removed and event['authority']==([] if removed else [owner]))
            require(event['serving']==([owner] if ad in (102,104) or (ad==303 and not removed) else []))
    require(seen=={ad:list(range(1,n+1)) for ad,n in expected.items()})


def cap(row, admission):
    require(row==dict(code=200,body=dict(reliable=True,strictHeaders=True,admission=admission)))


def topology(ready, observed):
    shards(ready)
    cap(ready['cap'], False)
    cap(observed['cap'], True)
    require(ready['query']['code']==404)
    for row in (ready,observed):
        require(row['node']['routers']==1 and row['node']['workers']==row['node']['publishers']==0)
    db = ready['shards'][0]
    lease = observed['lease']
    require(lease['sourceId']==ready['source'] and lease['topicId']==db['topic_id']
            and lease['clusterId']==db['cluster_id'] and lease['groupId']==ready['target']
            and lease['state']=='RUNNING' and lease['fence']>0 and lease['workerId']
            and observed['offsets']==[dict(partitionId=0,startOffset=0,nextOffset=3)])
    events(observed, {102:1,103:1,303:1})


def inventory(rows):
    result = defaultdict(dict)
    require(len({r['ad'] for r in rows})==len(rows))
    for row in rows:
        require(row['owner']%2==row['shard'])
        result[row['owner']][row['ad']] = row['review']
    require(set(result)=={1,2,3,4})
    for ads in result.values():
        require(len(ads)==12 and len(set(ads.values()))>=2)
    return result


def owner(ready, observed):
    cap(ready['cap'], True)
    expected = inventory(ready['facts'])
    require(len(observed['pages'])==4)
    for number, (first,second,filtered,changed) in enumerate(observed['pages'],1):
        require(first['code']==second['code']==200 and filtered['code']==changed['code']==409)
        left,right = first['body'],second['body']
        require(len(left['items'])==10 and len(right['items'])==2 and left['nextCursor']
                and not right.get('nextCursor'))
        rows = left['items']+right['items']
        require([a['adId'] for a in rows]==sorted(expected[number])
                and all(a['advertiserId']==number and expected[number][a['adId']]==a['reviewStatus'] for a in rows))
    require(observed['limit']['code']==200 and observed['overflow']['code']==503
            and [x['advertiserId'] for x in observed['limit']['body']['items']]==list(range(1,11)))
    require(observed['revoked']['code']==observed['stale']['code']==409)
    require(len({w['command'] for w in observed['writes']})==len(observed['writes'])==13)
    for w in observed['writes']:
        require(w['code']==w['query']['code']==200 and w['query']['body']['commandId']==w['command']
                and w['query']['body']['state']=='COMPLETED')
    require(observed['update']==observed['root']==200)
    for name in ('regular','created'):
        query=observed[name]
        require(query['code']==200 and query['body']['state']=='COMPLETED' and query['body']['hasResult'] is True)
    require(observed['regular']['body']['advertiserId']=='1' and int(observed['created']['body']['advertiserId'])>4)


def fanout(ready, fault, observed, disabled, recovered):
    shards(ready)
    require(ready['shards']==disabled['shards'] and ready['container']==fault['container']==disabled['container']
            and fault['running'] is False and observed['page']['code']==503 and recovered['page']['code']==200)
    lease=ready['lease']
    spent, = lease['paused']['targets']
    resumed, = lease['done']['targets']
    require(lease['attempts']==3 and lease['exit']!=0 and lease['stale'] is False
            and lease['id']==lease['paused']['id']==lease['done']['id']
            and lease['paused']['state']=='PARTIAL' and lease['done']['state']=='COMPLETED'
            and spent['errorType']=='OBSERVATION_LEASE_EXHAUSTED' and spent['state']=='PAUSED'
            and spent['childCommandId']==resumed['childCommandId'] and resumed['round']==2
            and resumed['state']=='COMPLETED' and lease['fence']<lease['done']['fence'])
    a,b=ready['requests']
    require(a==b and len(a)==64 and ready['conflict']=='CONFLICT')
    before, partial, after = (phase['batch'] for phase in (ready,observed,recovered))
    require(partial==disabled['before'] and not disabled['pending']
            and before['id']==partial['id']==after['id']
            and partial['state']=='PARTIAL' and after['state']=='COMPLETED'
            and before['fence']<partial['fence']<after['fence'])
    for batch in (before,partial,after):
        require([r['targetId'] for r in batch['targets']]==[2,3])
        require([r['childCommandId'] for r in batch['targets']]==[r['childCommandId'] for r in before['targets']])
        require(all(r['pageSha256']==a for r in batch['targets']))
    done,paused=partial['targets']
    require(done['state']=='COMPLETED' and paused['state']=='PAUSED' and paused['attempts']==3
            and done==after['targets'][0] and after['targets'][1]['round']==2
            and after['targets'][1]['state']=='COMPLETED' and recovered['child']==observed['child'])
    events(recovered,{102:1,104:2,303:3})
    for name, target in [('child',done),('resumed',paused)]:
        row, = recovered[name]
        event, = [e for e in recovered['diff'] if e['command_id']==target['childCommandId']]
        require(row['command_id']==target['childCommandId'] and row['state']=='COMPLETED'
                and row['event_id']==event['event_id'] and row['payload_sha256']==event['payload_sha256'])
    delete=recovered['delete']
    tombstone, = [e for e in recovered['diff'] if e['ad_id']==303 and e['aggregate_version']==3]
    require(delete['upstream']==delete['query']['code']==delete['retry']==200 and delete['failure']
            and delete['query']['body']['state']=='COMPLETED'
            and tombstone['command_id']==delete['id']==delete['query']['body']['commandId'])
    first,last=recovered['copies']
    require(first['digest']==last['digest']==row['payload_sha256'] and first['offset']<last['offset']
            and recovered['stale'] is False and recovered['newFence']>recovered['oldFence']
            and recovered['late']>max(e['broker_offset'] for e in recovered['diff'])
            and recovered['position'][0]['nextOffset']==recovered['late']+1)


def verify_case(spec, rows):
    try:
        binding=rows[0]['binding']
        key='17/'+binding['case']
        require(binding['item']=='17' and SCENARIOS[key]=={k:spec[k] for k in ('requires','fault')})
        data=[r['data'] for r in rows]
        require(all(r['target']==marker(binding,key) and r['source']==str(uuid.UUID(data[0]['source'])) for r in data))
        {'17/topology':topology,'17/owner':owner,'17/fanout':fanout}[key](*data)
        return 'PASS','CATALOG_VERIFIED'
    except (ValueError,KeyError,IndexError,TypeError,AttributeError):
        return 'FAIL','CATALOG_MISMATCH'


def recovery_step(stage, ctx):
    """交 13 恢复两片、半批次和实际删除，遇单库或同库配置拒绝执行。"""
    from batch2_ad_host import recovery_host
    if stage!='cleanup':
        require(ctx['domain']=='catalog' and len(ctx['shards'])==2
                and len({int(db['PGPORT']) for db in ctx['shards']})==2)
    return recovery_host(stage,ctx,'recsys-advertiser','com.recsys.advertiser.catalog.Batch2CatalogRecovery')
