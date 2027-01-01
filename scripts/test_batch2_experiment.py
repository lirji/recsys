from copy import deepcopy
import unittest

import batch2_experiment as x


class ExperimentProofTest(unittest.TestCase):
    def setUp(self):
        self.batch=x.trial(x.register(),'trial')

    def read(self,b,key='ab'):
        return x.independent(b[key],b['trial'][key],b['design'],key)

    def test_power_and_guardrails(self):
        self.assertEqual(self.read(self.batch,'aa')['raw_diff'],0)
        result=self.read(self.batch)
        self.assertEqual((result['requests'],result['request_replays'],result['unique_visible']),(402,1,400))
        self.assertEqual((result['required_baseline'],result['required_treatment']),(150,150))
        self.assertAlmostEqual(result['raw_lo'],.15810104)
        self.assertAlmostEqual(result['raw_hi'],.34189896)
        self.assertAlmostEqual(result['cuped_diff'],.25)
        self.assertAlmostEqual(result['v1_error_rate'],1/202)
        self.assertEqual(result['fallback'],1)

    def test_missing_failure_or_changed_member_blocks(self):
        for name in ('member','missing','stale','immature','duplicate','source'):
            with self.subTest(name=name),self.assertRaises(ValueError):
                self.read(x.inject(self.batch,name))

    def test_click_right_edge_and_duplicate_owner(self):
        sample=deepcopy(self.batch)
        action=sample['ab']['actions'][2]['fact']
        visible=next(v['fact'] for v in sample['ab']['visible'] if v['fact']['id']==action['exposure'])
        action['at']=visible['at']+1000
        with self.assertRaises(ValueError):
            self.read(sample)
        requests=self.batch['trial']['ab']['requests']
        requests[401]['exposures']=['ab-live-1']
        with self.assertRaises(ValueError):
            self.read(self.batch)

    def test_sidecar_preserves_source_and_early_click(self):
        # 本人来源夹具不参与沙箱统计，时间早于可见的点击按接受但未归因处理。
        ledger=dict(run='flow', source='ISOLATED')
        source=dict(trial=ledger)
        for key in ('aa','ab'):
            ref=key+'-visible'
            common=dict(user='u',arm='v1',version=key)
            request=dict(common,id=key,member='a',at=50,success=True,exposures=[ref])
            ledger[key]=dict(effectiveFrom=0,effectiveTo=100,members=['a'],requests=[request],expectedRequests=1)
            plan=dict(start=0,end=100,horizon=20,watermark=120,source='ISOLATED',scope='org',scene='feed',
                      holesClosed=True,version=key)
            fact=dict(common,id=ref,at=60,traffic='ISOLATED',accepted=True,item='movie',requested='v1',
                      served='rule',artifact='test')
            receipt=dict(fact=fact,scope='org',scene='feed',qualified=True,issued=52,expires=100)
            event=dict(action='CLICK',version=key,fact=dict(common,id='click',exposure=ref,at=59,item='movie',
                                                          traffic='ISOLATED',verified=True))
            source[key]=dict(plan=plan,visible=[receipt],actions=[event])
        stage=x.isolated_lineage(source,'flow')['stages']['ab']
        self.assertEqual((stage['visible'],stage['early'],stage['clicks']),(1,1,0))
        source['ab']['visible'][0]['fact']['traffic']='SANDBOX'
        with self.assertRaises(ValueError):
            x.isolated_lineage(source,'flow')

    def test_missing_isolated_input_never_fabricates_trial(self):
        import tempfile
        with tempfile.TemporaryDirectory() as data:
            out=[]
            x.run_case('12/seal',None,dict(data=data,runId='trial'),lambda s,d:out.append((s,d)))
            self.assertEqual(out,[('blocked',dict(reason='ISOLATED_LEDGER_REQUIRED'))])

    def test_mutations_have_unique_sealed_inputs(self):
        pins={x.sha(x.inject(self.batch,n)['trial']) for n in x.GUARDS}
        self.assertEqual(len(pins),len(x.GUARDS))
        self.assertNotIn(x.sha(self.batch['trial']),pins)



class PersonalLedgerTest(unittest.TestCase):
    def setUp(self):
        self.run='bd470819-ff19-47d4-8d22-ada55cad45da'
        rows=[dict(operation_id='op'+n,delivery_id='del'+n,scope='local48',scene='FEED',experiment_version='v1',
                   user_id=7,bucket='rank:v1',requested='v1',served='rule',reason='ok',artifact='test-build',
                   state='COMPLETE',slots=1,created=t,issued_ms=t+2,expires_ms=t+300002,
                   policy_version='natural-text-v1',traffic='ISOLATED',approval='ISOLATED',active=True,revoked=False,
                   ratio=5000,duration_ms=1000,exposure_id='exp'+n,item_id=t,position=1,receipt_ref='ref'+n)
              for n,t in [('1',100),('2',1300)]]
        receipt=[dict(rows[0],kind=kind,accepted_ms=t,observed_ms=t,event_id=kind,visible_state='PUBLISHED',
                      visible=True,focused=True,rejection=None,status='PUBLISHED',behavior_id=1,action='CLICK')
                 for kind,t in [('VISIBLE',1150),('CLICK',1250)]]
        self.proof=dict(run=self.run,target='flow',version='v1',clock=dict(facts=2,waiting=0,pending=0,unsent=0,watermark=2303),
                        horizon=1000,members=[dict(members=['a'],from_ms=1,to_ms=10000,max_gap_ms=15000)],
                        anchors=[dict(instance='a',boot='one',version='v1',at_ms=t) for t in (10,5000)],
                        windows=[dict(version='v1',from_ms=10,to_ms=5000)],delivery=rows,receipt=receipt,exposure=[rows[0]],
                        pages=[dict(operation_id=r['operation_id'],delivery_id=r['delivery_id'],exposures=[r['exposure_id']])
                               for r in rows])

    def test_collate_and_reject_wrong_authority_or_missing_fact(self):
        source=x.personal_trial(self.proof,self.run)
        self.assertEqual(set(source),{'trial','personal'})
        self.assertEqual(x.isolated_lineage(source,self.run)['stages']['personal'],
                         dict(requests=2,failed=0,delivered=2,visible=1,early=0,clicks=1))
        for path,invalid in [(('run',),'other'),(('clock','watermark'),2302),(('clock','pending'),1),
                             (('delivery',0,'revoked'),True),(('delivery',0,'approval'),None),
                             (('delivery',0,'artifact'),None),(('delivery',1,'experiment_version'),'v2'),
                             (('exposure',0,'served'),'onnx'),(('anchors',1,'boot'),'restart'),
                             (('receipt',1,'traffic'),'SANDBOX'),(('receipt',1,'user_id'),88),
                             (('pages',1,'operation_id'),'op1'),(('members',0,'members'),['a','b'])]:
            proof=deepcopy(self.proof)
            proof['exposure']=deepcopy(proof['exposure'])
            obj=proof
            for k in path[:-1]:
                obj=obj[k]
            obj[path[-1]]=invalid
            with self.subTest(path=path),self.assertRaises(ValueError):
                x.personal_trial(proof,self.run)

    def test_capture_without_approval_or_execution_never_produces_authority(self):
        import json
        from unittest.mock import Mock
        lab=Mock(run_id=self.run)
        data=dict(fact=dict(receipt=self.proof['receipt']),target='flow',version='v1')
        pages=[dict(operationId=p['operation_id'],deliveryId=p['delivery_id'],
                    items=[dict(exposureId=e) for e in p['exposures']]) for p in self.proof['pages']]
        data.update(ui=dict(view=pages[0]),later=pages[1])
        for patch,reason in [({'artifact':None},'ISOLATED_EXECUTION_REQUIRED'),
                             ({'approval':None},'ISOLATED_APPROVAL_REQUIRED')]:
            lab.sql.return_value=json.dumps(dict(self.proof['delivery'][0],**patch))
            self.assertEqual(x.capture_personal(lab,data),dict(blocked=reason))
        lab.sql.side_effect=['\n'.join(map(json.dumps,self.proof['delivery'])),
                             json.dumps({k:self.proof[k] for k in ('anchors','windows','members')})
                             .replace('}, {', '},\n {')]
        lab.behavior.side_effect=[json.dumps(self.proof['clock']),json.dumps(self.proof['exposure'][0])]
        self.assertEqual(x.capture_personal(lab,data),self.proof)
        for call in lab.sql.call_args_list + lab.behavior.call_args_list:
            self.assertTrue(call.args[0].startswith('SELECT to_jsonb(t) FROM ('))

    def test_frozen_archive_requires_one_closed_source(self):
        import hashlib
        import json
        from pathlib import Path
        import tempfile
        digest=lambda payload:hashlib.sha256(payload.encode()).hexdigest()
        bound=dict(attempt=1,runId=self.run,scope='s',revision='rev',item='15',case='visible-click',
                   inputSha256='i',resourceSha256='r')
        ready=dict(target='flow',version='v1')
        pages=[dict(operationId=p['operation_id'],deliveryId=p['delivery_id'],
                    items=[dict(exposureId=e) for e in p['exposures']]) for p in self.proof['pages']]
        data=dict(ready,ui=dict(view=pages[0]),later=pages[1],lineage=self.proof,fact=dict(receipt=self.proof['receipt']))
        events=''.join(json.dumps(dict(stage=s,data=value,binding=bound,seq=n))+'\n' for n,(s,value) in enumerate(
            [('begin',{}),('ready',ready),('observed',data),('closed',dict(pending=[]))],1))
        result=json.dumps(dict(bound,status='PASS',exitCode=0,eventsSha256=digest(events)))
        key='15/visible-click'
        summary=json.dumps(dict(runId=self.run,revision='rev',scenarios={key:'PASS'},attempts={key:dict(sha256=digest(result))}))
        pin=dict(runId=self.run,summary=digest(summary))
        archive=dict(summary=summary,result=result,events=events,closed=pin)
        self.assertEqual(x.archived_proof(archive,pin),self.proof)
        for field in ('summary','events','result'):
            with self.assertRaises(ValueError):
                x.archived_proof(dict(archive,**{field:archive[field]+' '}),pin)
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp).resolve()
            prior=root/self.run
            case=prior/'15'/'visible-click'/'1'
            case.mkdir(parents=True)
            (case/'events.jsonl').write_text(events)
            (case/'result.json').write_text(result)
            (prior/'summary.json').write_text(summary)
            (prior/'closed.json').write_text(json.dumps(pin))
            for mode in ('register','seal'):
                current=root/'new'/'12'/mode/'1'
                current.mkdir(parents=True)
                evidence=[]
                def emit(stage,payload):
                    evidence.append(dict(stage=stage,data=payload,binding=dict(case=mode,runId='new')))
                x.run_case('12/'+mode,current,dict(runId='new',personalSource=pin),emit)
                self.assertEqual(x.verify_case({},evidence)[0],'PASS')
            self.assertEqual(json.loads((current/'isolated'/'trial.json').read_text())['run'],self.run)
            self.assertEqual(json.loads((current/'trial'/'trial.json').read_text())['run'],'new')


if __name__=='__main__':
    unittest.main()
