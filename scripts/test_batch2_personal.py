import unittest
import batch2_personal as p


class Personal(unittest.TestCase):
    def test_broker_limits_match_seen(self):
        from unittest.mock import Mock, patch
        with patch.object(p.identity, 'run') as run, patch.object(p.identity, 'wait'):
            p.broker(Mock(),'personal-rx123')
        calls=[call.args for call in run.call_args_list if '--create' in call.args]
        self.assertEqual({args[args.index('--topic')+1] for args in calls},{p.TOPIC,p.VISIBLE})
        for args in calls:
            self.assertTrue({'cleanup.policy=delete','max.message.bytes=1048576'} <=
                            {args[i+1] for i,key in enumerate(args) if key=='--config'})

    def test_coordinator_requires_exact_absent_group(self):
        from unittest.mock import patch
        with patch.object(p.identity, 'run') as run:
            for message in ('TimeoutException', "Error: Consumer group 'other' does not exist.",'Stable'):
                run.return_value=message
                self.assertFalse(p.coordinator_ready('container','personal-rx123'))
            run.return_value="Error: Consumer group 'personal-rx123' does not exist."
            self.assertTrue(p.coordinator_ready('container','personal-rx123'))
            self.assertIn('--state',run.call_args.args)

    def test_binding_before_launch(self):
        out=[]
        p.run_case('15/visible-click', None, {}, lambda *args: out.append(args))
        self.assertEqual(out,[('blocked',{'reason':'IDENTITY_INPUTS_MISSING'})])

    def test_sid_missing(self):
        out=[]
        p.run_case('35/device', None, {'images': ['a'], 'trustedSid':False},lambda *args: out.append(args))
        self.assertEqual(out,[('blocked',{'reason':'TRUSTED_SID_REQUIRED'})])

    def test_decay_and_boundaries(self):
        weights = [dict(item='a', category='x', click=True, dwell=0, play=0, at=100)]
        self.assertAlmostEqual(p.rescore(0.8,'x',weights,100),0.84)
        self.assertAlmostEqual(p.rescore(0.8,'x',weights,120100),0.82)
        self.assertAlmostEqual(p.rescore(0.8,'y',weights,100),0.8)
        self.assertEqual(p.rescore(0,'x',weights,100),0)
        with self.assertRaises(ValueError):
            p.rescore(0.8,'x',weights*2,100)

    def test_no_artifact_or_forged_source(self):
        for variant in ({'traffic':'SANDBOX','artifact':'a'},{'traffic':'ISOLATED','artifact':None}):
            with self.assertRaises(ValueError):
                p.lineage([variant], 'run')


    def test_source_export_denies_auth_data(self):
        with self.assertRaises(ValueError):
            p.assert_recovery_rows({'token':'credential'})
        with self.assertRaises(ValueError):
            p.assert_recovery_rows({'data':[{'Authorization':'Bearer ignored'}]})


    def test_no_recovery_cross_role_or_fabricated_versions(self):
        self.assertEqual({}, p.recovery_step('cleanup',{}))
        with self.assertRaises(ValueError):
            p.recovery_step('seed',dict(domain='natural',shards=[],pg={}))
        with self.assertRaises(ValueError):
            p.merge_extension('seed',dict(expected=[],refs={}),dict(expected=[dict(key='35/b')],offsets=[],refs={}))

    def test_extension_evidence_stays_separate(self):
        base=dict(expected=[dict(key='15/x')],commits=[dict(atMs=5)],watermarks={'revocation':'a','deletion':'b'})
        image=dict(expected=[dict(key='41/x')],commits=[dict(atMs=4)],watermarks={'revocation':'c','deletion':'d'})
        result=p.merge_extension('delta',base,image)
        self.assertEqual([4,5],[c['atMs'] for c in result['commits']])
        self.assertEqual(['15/x','41/x'],[r['key'] for r in result['expected']])
        self.assertEqual(64,len(result['watermarks']['revocation']))


if __name__=='__main__':
    unittest.main()
