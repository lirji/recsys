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


if __name__=='__main__':
    unittest.main()
