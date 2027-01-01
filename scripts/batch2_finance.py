"""45 从逐笔变动、双边凭证及独立沙箱回单复算，金额全程使用整数微元。"""
import csv
import json
from collections import defaultdict
from decimal import Decimal

from batch2_ad_host import launch, marker, remaining_case, require

SCENARIOS = {
    '45/approve': dict(requires=[], fault=None),
    '45/dispatch': dict(requires=['45/approve'], fault='ACK_LOST'),
    '45/daily': dict(requires=['45/dispatch'], fault='REPORT_MISSING'),
    '45/asymmetric': dict(requires=['45/daily'], fault='RESTORE_SKEW'),
}
UNIT = 1_000_000
SIDES = {'TOP_UP': ('CLEARING','LIABILITY'), 'CHARGE': ('LIABILITY','REVENUE'),
         'REFUND': ('LIABILITY','CLEARING'), 'REVERSE': ('REVENUE','LIABILITY')}
FIELDS = ('posted','held','refunding','incoming')


def run_case(key, root, resources, emit):
    require(key in SCENARIOS)

    def observe(stage, data):
        require(data['target']==marker(resources,key))
        emit(stage,data)
        if stage in ('recovered','observed'):
            for name, fields in [('journal',('journal','movement','account')),('channel',('result','report','dispatch'))]:
                (root/(name+'-diff.json')).write_text(json.dumps({k:data[k] for k in fields},indent=2))
            with (root/'statements.csv').open('w',newline='') as stream:
                if data['statement']:
                    writer=csv.DictWriter(stream,fieldnames=data['statement'][0])
                    writer.writeheader()
                    writer.writerows(data['statement'])
        if 'reverse' in data:
            (root/'pending.json').write_text(json.dumps(data['reverse'],indent=2))

    launch(key,root,resources,observe,('recsys-ad',),'com.recsys.ad.trade.Batch2FinanceHost')


def running(moves):
    totals=dict.fromkeys(FIELDS,0)
    for index,move in enumerate(moves,1):
        require(index==move['version'])
        for key in FIELDS:
            require(type(move[key]) is int)
            totals[key]+=move[key]
            require(totals[key]>=0)
        require(totals['posted']>=totals['held']+totals['refunding'])
    return totals


def unique(rows, key):
    result={r[key]:r for r in rows}
    require(len(result)==len(rows))
    return result


def ledger(data):
    accounts=unique(data['account'],'advertiser_id')
    commands=unique(data['command'],'command_id')
    entries=unique(data['journal'],'entry_id')
    channels=unique(data['result'],'command_id')
    reports=unique(data['report'],'command_id')
    reviewed=set()
    for cmd in commands.values():
        if cmd['target']:
            target=commands[cmd['target']]
            require(cmd['target'] not in reviewed and target['actor']!=cmd['actor']
                    and cmd['state']=='APPLIED' and cmd['action'] in ('APPROVE','REJECT')
                    and all(cmd[k]==target[k] for k in ('amount','condition_sha','original','advertiser_id')))
            reviewed.add(cmd['target'])
            if cmd['action']=='APPROVE':
                require(cmd['expected_version']==target['expected_version']+1)
            else:
                require(target['state']=='REJECTED')
    for key,cmd in commands.items():
        if cmd['target'] is None and cmd['state']!='REVIEW':
            require(key in reviewed)
        require((cmd['state']=='POSTED')==(key in entries))
    for key,result in channels.items():
        cmd=commands[key]
        require(all(result[k]==cmd[k] for k in ('amount','condition_sha','action','advertiser_id')))
        require(cmd['state'] in (('POSTED','QUEUED','UNKNOWN') if result['success'] else ('DECLINED',)))
    for key,report in reports.items():
        require(channels[key]['success'] is True and
                all(report[k]==channels[key][k] for k in ('amount','proof','action','advertiser_id')))
    reversed_refs=set()
    changes=unique([m for m in data['movement'] if m['posted']!=0],'ref')
    require(entries.keys()==changes.keys())
    flows=defaultdict(lambda:[0,0])
    for key,entry in entries.items():
        kind=entry['kind']
        delta=changes[key]
        require((entry['debit'],entry['credit'])==SIDES[kind] and entry['amount']>0)
        side=int(entry['debit']=='LIABILITY')
        require(delta['posted']==entry['amount']*(1-2*side) and
                all(entry[k]==delta[k] for k in ('version','day_id','kind','advertiser_id')))
        flows[entry['advertiser_id'],entry['day_id']][side]+=entry['amount']
        if kind=='REVERSE':
            ref=entry['original']
            require(ref not in reversed_refs and entries[ref]['kind']=='CHARGE'
                    and entries[ref]['amount']==entry['amount'])
            reversed_refs.add(ref)
        if kind in ('TOP_UP','REFUND'):
            require(channels[key]['success'] is True and entry['proof']==channels[key]['proof']
                    and entry['amount']==channels[key]['amount'])
    for table in ('account','command','movement','journal','result','report','statement','dispatch'):
        require(all(r['scope']==data['scope'] and r['advertiser_id'] in accounts for r in data[table]))
    for owner,account in accounts.items():
        moves=[m for m in data['movement'] if m['advertiser_id']==owner]
        totals=running(moves)
        require(account['currency']=='CNY' and account['traffic']=='ISOLATED' and account['version']==len(moves)
                and all(totals[k]==account[k] for k in FIELDS))
        day=account['first_day']
        opening=0
        for row in data['statement']:
            if row['advertiser_id']!=owner:
                continue
            require(row['day_id']==day and row['opening']==opening)
            if row['state']=='CLOSED':
                incoming,outgoing=flows[owner,day]
                require(row['difference']==row['unmatched']==0 and row['inflow']==incoming
                        and row['outflow']==outgoing and row['closing']==opening+incoming-outgoing)
                opening=row['closing']
                day+=1
            else:
                require(row['state']=='OPEN' and row['unmatched']>0)
        require(account['closed_day']==(day-1 if day>account['first_day'] else None))
    main=accounts[7]
    balance=data['balance']
    require(all(Decimal(balance[k])*UNIT==main[k] for k in FIELDS)
            and Decimal(balance['available'])*UNIT==main['posted']-main['held']-main['refunding'])


def approve(ready, final):
    rejects=final['rejects']
    require(set(rejects)=={'read','cross','intent','self','amount','version','creating','delivering','wrong','repeat'}
            and 'ACCEPTED' not in rejects.values() and final['submitted']==final['replay']
            and final['submitted']['state']=='REVIEW' and len(final['account'])==2)
    require([(e['kind'],e['amount']) for e in sorted(final['journal'],key=lambda r:r['version'])]
            ==[(k,n*UNIT) for k,n in zip(('TOP_UP','CHARGE','REFUND','REVERSE'),(100,9,20,9))])
    require([r['closing'] for r in final['statement']]==[71*UNIT,80*UNIT]
            and final['account'][1]['version']==0)


def dispatch(ready, fault, observed, disabled, final):
    key=ready['key']
    require(not ready['result'] and fault['receipt']['state']==observed['query']['state']=='UNKNOWN'
            and observed['query']['commandId']==key and not observed['journal']
            and observed['balance']['dispatching'] is False and observed['account'][0]['incoming']==100*UNIT)
    require(fault['result']==observed['result']==disabled['result'] and len(disabled['result'])==1
            and disabled['result'][0]['command_id']==key and len(disabled['receipts'])==7
            and all(r['state']=='POSTED' and r['commandId']==key for r in disabled['receipts']))
    require(len(final['refunds'])==2 and final['refunds'].count(None)==1 and final['declined']['state']=='DECLINED'
            and final['rollback']=='UNKNOWN' and final['retried']['state']=='POSTED'
            and final['account'][0]['posted']==107*UNIT and len(final['journal'])==2)


def daily(ready, fault, observed, disabled, final):
    require([r['advertiser_id'] for r in ready['account']]==list(range(7,58)))
    require(ready['key']==fault['result'][0]['command_id'] and not fault['report']
            and not observed['report'] and observed['skip']!='ACCEPTED'
            and observed['first']==dict(cursor=56,closed=49,pending=1)
            and observed['next']==dict(cursor=0,closed=1,pending=0))
    rows=observed['statement']
    require(len(rows)==51 and rows[0]['state']=='OPEN' and rows[0]['unmatched']==1
            and all(s['state']=='CLOSED' for s in rows[1:]))
    require(len(disabled['report'])==1 and final['repair']['closed']==1
            and rows[1:]==final['statement'][1:] and final['closed']==final['retry']
            and final['statement'][0]['closing']==15*UNIT)


def asymmetric(ready, fault, observed, disabled, final):
    paid,unsent=ready['paid'],ready['unsent']
    require(ready['system']!=fault['system']==observed['system']==disabled['system']==final['system']
            and not ready['result'] and ready['command']==fault['command'] and fault['lost']['state']=='UNKNOWN'
            and len(fault['result'])==1 and fault['result'][0]['command_id']==paid)
    require(observed['retry']==0 and observed['blocked']['state']=='OPEN' and observed['balance']['dispatching'] is False
            and observed['account'][0]['posted']==12*UNIT and observed['account'][0]['incoming']==3*UNIT
            and unique(observed['dispatch'],'command_id')[unsent]['attempts']==0)
    reverse=disabled['reverse']
    require(not reverse['result'] and reverse['journal'][0]['entry_id']==paid
            and {r['command_id'] for r in reverse['gaps']}=={paid,unsent}
            and reverse['blocked']['state']=='OPEN' and reverse['blocked']['unmatched']>0
            and all(reverse['balance'][key] is False for key in ('delivering','dispatching','creating')))
    require([s['closing'] for s in final['statement']]==[12*UNIT,15*UNIT]
            and {r['command_id'] for r in final['result']}=={paid,unsent})


def verify_case(spec, rows):
    try:
        binding=rows[0]['binding']
        key='45/'+binding['case']
        require(binding['item']=='45' and SCENARIOS[key]=={k:spec[k] for k in ('requires','fault')})
        data=[r['data'] for r in rows]
        for phase in data:
            require(phase['target']==marker(binding,key) and phase['scope']==data[0]['scope'])
            ledger(phase)
        final=data[-1]
        require(all(r['state']=='CLOSED' for r in final['statement']) and all(r['done'] for r in final['dispatch'])
                and not any(final['account'][0][k] for k in ('held','refunding','incoming'))
                and len(final['report'])==sum(r['success'] for r in final['result']))
        {'45/approve':approve,'45/dispatch':dispatch,'45/daily':daily,'45/asymmetric':asymmetric}[key](*data)
        return 'PASS','FINANCE_RECONCILED'
    except (ValueError,KeyError,IndexError,TypeError,AttributeError,ArithmeticError):
        return 'FAIL','FINANCE_MISMATCH'


def recovery_entry(stage,fields):
    """13 扩展按原充值号区分已收未确认和已核账，禁止缺渠道依据时补写。"""
    row={k:fields[k] for k in ('command','state','amount','channel','journal')}
    require(row['command'] and type(row['amount']) is int and row['amount']>0 and row['channel'] is True)
    require(row['state']==('UNKNOWN' if stage=='seed' else 'POSTED') and row['journal'] is (stage!='seed'))
    return dict(key='45/'+row['command'],fields=row)
