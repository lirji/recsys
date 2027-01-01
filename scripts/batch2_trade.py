"""18 受控投放与期初影子核对。旧日志无资格凭据时不推断余额或已扣金额。"""
import csv
import hashlib
import json
from collections import Counter
from pathlib import Path

from batch2_ad_host import launch, marker, remaining_case, require, recovery_host

SCENARIOS = {
    '18/owner': dict(requires=[],fault=None),
    '18/final-slot': dict(requires=['18/owner'],fault=None),
    '18/settle': dict(requires=['18/final-slot'],fault='ISSUE_ACK_LOST'),
    '18/migration': dict(requires=['18/settle'],fault=None),
}


def classify(owner, family, count, result):
    if not owner:
        return 'NO_OWNER'
    if family not in ('CPC','CPA','CPM'):
        return 'UNSUPPORTED'
    if count!=1:
        return 'DUPLICATE'
    if result not in ('CHARGED','RELEASED','HELD'):
        return 'UNKNOWN'
    return 'MAPPED'


def openings(ads, facts):
    owners={ad:(owner,family) for ad,owner,family in ads}
    require(len(owners)==len(ads))
    counts=Counter(ref for ref,*_ in facts)
    for ref,ad,day,quote in facts:
        owner,family=owners.get(ad,(None,None))
        # charged_price 只有历史报价含义。无原命令和可见证据时保持未决，绝不能记成零余额。
        yield dict(owner=owner,day=day,request=ref,family=family,price=quote,currency=None,qualification=None,
                   captured=None,held=None,due=None,command=None,destination=None,
                   reason=classify(owner,family,counts[ref],None))


def shadow(root, resources, emit):
    path=Path(resources['data'])/'business'

    def load(name):
        with (path/name).open() as stream:
            return list(csv.DictReader(stream))

    target=marker(resources,'18/migration')
    ads=[[r['ad_id'],r['advertiser_id'],r['optimization_type']] for r in load('ad.csv')]
    facts=[[r['request_id'],r['ad_id'],r['ts'][:10],r['charged_price']] for r in load('ad_event.csv')
           if r['event_type']=='IMPRESSION']
    emit('ready',dict(target=target,ads=ads,facts=facts))
    output=root/'opening-diff.csv'
    rows=list(openings(ads,facts))
    output.write_bytes(as_csv(rows))
    emit('observed',dict(target=target,output=hashlib.sha256(output.read_bytes()).hexdigest(),
                         counts=Counter(r['reason'] for r in rows)))


def as_csv(rows):
    from io import StringIO
    stream=StringIO(newline='')
    writer=csv.DictWriter(stream,fieldnames=rows[0])
    writer.writeheader()
    writer.writerows(rows)
    return stream.getvalue().encode()


def migration(ready, final):
    require(len(ready['facts'])==5760 and len(ready['ads'])==768)
    rows=list(openings(ready['ads'],ready['facts']))
    require(final['counts']==Counter(r['reason'] for r in rows)
            and all(not r['destination'] and r['reason'] in ('UNKNOWN','UNSUPPORTED') for r in rows)
            and hashlib.sha256(as_csv(rows)).hexdigest()==final['output'])


def recovery_step(stage, ctx):
    if stage!='cleanup':
        require(ctx['domain']=='billing' and len(ctx['shards'])==1)
    payload=recovery_host(stage,ctx,'recsys-ad','com.recsys.ad.billing.Batch2BillingRecovery')
    if ctx.get('phase')=='extended' and stage in ('seed','delta','read'):
        from batch2_uplift import recovery_entry as trial
        from batch2_finance import recovery_entry as finance
        # 沙箱以同一事务域读取两组状态。清单按业务原号拆分，分别参与回切对账。
        name='restored' if stage=='read' else 'expected'
        rows=payload[name]
        combined,=[r['fields'] for r in rows if r['key']=='trial-finance']
        separate=[trial(combined),finance(stage,combined)]
        require(combined==separate[0]['fields']|separate[1]['fields'])
        payload[name]=[r for r in rows if r['key']!='trial-finance']+separate
    return payload


def feed_input(data):
    """只接受本批目录下的已签发自然操作，输入不能指定任意文件或替换过期时间。"""
    import os
    import time
    import uuid
    run=os.environ.get('BATCH2_FEED_RUN','')
    require(str(uuid.UUID(run))==run)
    folder=Path(data)/'isolated'/run
    manifest=folder/'feed.json'
    proof=folder/'flow-joins.json'
    for path in (manifest,proof):
        require(path.resolve()==path and path.is_file() and path.stat().st_size<4_000_000)
    record=json.loads(manifest.read_text())
    require(record['runId']==run and record['flowSha256']==hashlib.sha256(proof.read_bytes()).hexdigest()
            and record['issuedMs']<=time.time_ns()//1_000_000<record['expiresMs']<=record['issuedMs']+300_000)
    require(str(uuid.UUID(record['contextRef']))==record['contextRef'] and record['deliveryId'])
    require(2<=record['size']<=50 and len(set(record['orderedItemIds']))==len(record['orderedItemIds']))
    return {k:record[k] for k in ('runId','flowSha256','deliveryId','subject','source','contextRef',
                                  'orderedItemIds','size','issuedMs','expiresMs')}


def run_case(key, root, resources, emit):
    require(key in SCENARIOS)
    if key=='18/migration':
        return shadow(root,resources,emit)
    if key=='18/final-slot':
        try:
            feed=feed_input(resources['data'])
        except (ValueError,KeyError,TypeError,OSError):
            emit('blocked',dict(reason='FEED_CONTEXT_REQUIRED'))
            return
        (root/'feed.json').write_text(json.dumps(feed))

    def observe(stage,data):
        emit(stage,data)
        if 'records' in data:
            (root/'qualification-diff.json').write_text(json.dumps(data['records'],indent=2))
            if key=='18/settle':
                (root/'outbox-inbox.json').write_text(json.dumps([dict(sent=r['sent'],events=r['snapshot']['outbox'])
                                                                  for r in data['records']],indent=2))

    launch(key,root,resources,observe,('recsys-ad-serving',),'com.recsys.adserving.grpc.Batch2TradeHost')


def snapshots(records,field):
    require(len(records)==6 and len({r[field]['database'] for r in records})==6)
    require({(r[field]['rpc'],r[field]['charge']) for r in records}==
            {(rpc,c) for rpc in (True,False) for c in ('CPM','CPC','CPA')})
    for row in records:
        snap=row[field]
        require(snap['legacy']==0 and snap['account'][0]['traffic']=='ISOLATED')
        yield row,snap


def owner(ready, final):
    require(ready['system'].isdigit() and ready['sourceId'])
    for row,snap in snapshots(final['records'],'snapshot'):
        config=row['config']
        require(config['database']==snap['database'] and config['rpc']==snap['rpc']
                and config['before']['posted']=='0.000000')
        engine,service=config['nodes']
        require(engine['name']=='recsys-rec-engine' and service['name']=='recsys-ad-serving')
        for key in ('owners','workers','finance','conversions','stores'):
            require((engine[key],service[key])==((0,1) if snap['rpc'] else (1,0)))
        require(not snap['qualification'] and not snap['operation'] and not snap['budget']
                and snap['account'][0]['posted']==100_000_000 and len(snap['journal'])==1)
        maker,reviewer=sorted(snap['command'],key=lambda c:c['expected_version'])
        require(maker['actor']!=reviewer['actor'] and maker['state']=='POSTED'
                and reviewer['target']==maker['command_id'] and reviewer['state']=='APPLIED')


def held(view,snap):
    require(view['status']=='HELD' and view['issuedMs']<view['expiresMs']<=view['issuedMs']+300_000)
    slot,=[s for s in view['slots'] if s['sponsored']]
    require(slot['position']==2 and slot['itemId']=='42')
    q,=[q for q in snap['qualification'] if q['ref']==view['qualificationRef']]
    require(q['position_no']==2 and q['op_id']==view['operationId']
            and q['amount']=={'CPM':11000,'CPC':14000,'CPA':18000}[snap['charge']])
    require(len(snap['budget'])==3 and {b['tier'] for b in snap['budget']}=={0,1,2})
    return q


def verify_placements(feed,charge,original,final):
    """核对原批准项完整保留，新增行只允许来源不同。"""
    seed,=original
    require(seed['placement']=='flow-v1' and seed['approval']=='test' and seed['traffic']=='ISOLATED'
            and seed['charge']==charge and seed['issuing'] is True and seed['receiving'] is True)
    expected=[seed]
    if feed['source']!=seed['source']:
        expected.append(dict(seed,source=feed['source']))
    require(sorted(final,key=lambda row:row['source'])==sorted(expected,key=lambda row:row['source']))


def final_slot(ready,final):
    feed=final['feed']
    require(ready['sourceId'] and feed['issuedMs']<feed['expiresMs']<=feed['issuedMs']+300_000)
    for row,snap in snapshots(final['records'],'before'):
        verify_placements(feed,snap['charge'],row['originalPlacements'],row['finalPlacements'])
        view=row['view']
        q=held(view,snap)
        require(q['subject']==feed['subject'] and q['source']==feed['source'] and view['contextRef']==feed['contextRef']
                and view['expiresMs']<=feed['expiresMs'] and feed['issuedMs']<=view['issuedMs'])
        require(all(int(s['itemId']) in list(map(int,feed['orderedItemIds'])) for s in view['slots'] if not s['sponsored']))
        require(row['organic']['status']=='ORGANIC' and len(snap['qualification'])==1
                and q['state']=='HELD' and snap['account'][0]['held']==q['amount'])
        after=row['after']
        require(row['release']['accepted'] is True and after['account'][0]['held']==0
                and after['qualification'][0]['state']=='RELEASED' and len(after['journal'])==1)


def settle(ready,fault,observed,disabled,final):
    import base64
    before=ready['snapshot']
    require(not before['qualification'] and before['rpc'] is True)
    require(before['database']==fault['snapshot']['database']==observed['snapshot']['database']
            and observed['view']==disabled['replay'] and observed['view']['operationId']==ready['operation']
            and fault['snapshot']['qualification']==observed['snapshot']['qualification']
            and fault['error']=='PublicErrorException')
    require(final['records'][0]['view']==observed['view'])
    for row,snap in snapshots(final['records'],'snapshot'):
        q=held(row['view'],snap)
        require(q['state']=='CHARGED' and q['visible_ms']-q['issued_ms']>=1000
                and row['accepted']['accepted'] is True and row['retry']['status']=='CHARGED'
                and row['accepted']['commandId']==row['retry']['commandId']
                and row['released']['status']=='RELEASED' and len(snap['qualification'])==2)
        require(len(row['rejected'])>=3 and all(a['accepted'] is False for a in row['rejected']))
        if snap['charge']=='CPC':
            require(len(row['results'])==6 and sum(r['accepted'] for r in row['results'])==1)
        if snap['charge']=='CPA':
            require([r['settlement'] for r in row['results']]==['WAITING','CHARGED','CHARGED']
                    and len(snap['conversion_inbox'])==1)
        entry,=[e for e in snap['journal'] if e['kind']=='CHARGE']
        require(entry['entry_id']==q['settlement']=='ad:'+q['ref'] and entry['amount']==q['amount']
                and len(snap['journal'])==2 and snap['account'][0]['posted']==100_000_000-q['amount']
                and snap['account'][0]['held']==0)
        require(all(b['held']==0 and b['charged']==q['amount'] and b['day_id']==q['day_id'] for b in snap['budget']))
        require(len(row['sent'])==len(snap['outbox'])==5)
        for e in snap['outbox']:
            require(e['sent_ms'] and e['digest']==row['sent'][e['event_id']]==hashlib.sha256(base64.b64decode(e['payload'])).hexdigest())


def verify_case(spec, rows):
    try:
        binding=rows[0]['binding']
        key='18/'+binding['case']
        require(binding['item']=='18' and SCENARIOS[key]=={k:spec[k] for k in ('requires','fault')})
        data=[r['data'] for r in rows]
        require(all(r['target']==marker(binding,key) for r in data))
        {'18/owner':owner,'18/final-slot':final_slot,'18/settle':settle,'18/migration':migration}[key](*data)
        return 'PASS','PILOT_VERIFIED'
    except (ValueError,IndexError,KeyError,TypeError,AttributeError):
        return 'FAIL','PILOT_DIFFERENCE'
