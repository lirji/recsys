import unittest
import batch2_personal as p


class Personal(unittest.TestCase):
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


if __name__=='__main__':
    unittest.main()
